// Campagnes d'incidents des consignes (docs/bancs/campagnes.md) contre le vrai poste et le vrai simulateur, sans écran :
// charge nominale, alarmes simultanées (MET-10), coupure réseau (MET-06), base arrêtée (MET-08), poste redémarré (MET-07).
// À chaque étape : compteurs de /api/sante toutes les 0,5 s et vérification que chaque alerte est au bon patient.
//
//   NODE_TLS_REJECT_UNAUTHORIZED=0 node e2e/campagne-pannes.js [lits=1000] [sortie=target/campagnes]
//
// Prérequis : `mvn package`, certs/, ports 8443, 8444 et 9443 libres, PostgreSQL local (base « medmon_campagne » créée
// puis supprimée). L'arrêt de la base utilise pg_ctlcluster : à lancer en root sur une machine d'essai seulement.
'use strict';
const { spawn, execFileSync } = require('child_process');
const crypto = require('crypto');
const fs = require('fs');
const os = require('os');
const path = require('path');

const RACINE = path.resolve(__dirname, '..');
const LITS = Number(process.argv[2] || 1000);
const SORTIE = path.resolve(process.argv[3] || path.join(RACINE, 'target', 'campagnes'));
const PRIVE = fs.mkdtempSync(path.join(os.tmpdir(), 'medmon-campagne-'));
const CP = `${RACINE}/target/medical-monitoring.jar:${RACINE}/target/lib/*`;
const POSTE = 'https://localhost:8443';
const REGIE = 'https://localhost:8444';
const BASE = 'medmon_campagne';
const dormir = (ms) => new Promise((r) => setTimeout(r, ms));
const s = (ms) => `${(ms / 1000).toFixed(1)} s`;

const psql = (base, sql) => execFileSync('psql', ['-h', 'localhost', '-U', 'medmon', '-d', base, '-qtAc', sql],
  { stdio: ['ignore', 'pipe', 'ignore'], env: { ...process.env, PGPASSWORD: 'medmon' } }).toString().trim();
const pg = (action) => execFileSync('pg_ctlcluster', ['16', 'main', action, ...(action === 'stop' ? ['-m', 'fast'] : [])]);

function lancer(classe, reglages, journal) {
  const p = spawn('java', ['-Xmx1g', '-cp', CP, classe, reglages], { cwd: RACINE, stdio: ['ignore', 'pipe', 'pipe'] });
  const flux = fs.createWriteStream(path.join(SORTIE, journal), { flags: 'a' });
  p.stdout.pipe(flux); p.stderr.pipe(flux);
  return p;
}
const arreter = (p) => new Promise((r) => { if (!p || p.exitCode !== null) return r(); p.once('exit', r); p.kill('SIGTERM'); });

async function connecter(base, identifiant, motdepasse) {
  const r = await fetch(`${base}/api/connexion`, { method: 'POST', redirect: 'manual', body: new URLSearchParams({ identifiant, motdepasse }) });
  return r.headers.getSetCookie()[0].split(';')[0];
}

const releves = [];
let etape = 'demarrage';
let debut;
let cPoste, cRegie;
let N;   // patients admis en régime stable
const lire = async (chemin) => (await fetch(POSTE + chemin, { headers: { Cookie: cPoste }, signal: AbortSignal.timeout(5000) })).json();
const sante = async () => (await fetch(`${POSTE}/api/sante`, { signal: AbortSignal.timeout(2000) })).json();
async function regie(script) {
  const r = await fetch(`${REGIE}/api/executer`, { method: 'POST', headers: { Cookie: cRegie, 'X-Medmon-Action': '1' },
    body: new URLSearchParams({ script, cibles: 'tous', nom: etape }) });
  if (!r.ok) throw new Error(await r.text());
}
/** Chaque patient encore présent a son moniteur (des sorties ont lieu pendant la campagne), plus la connexion du SIH. */
const tousBranches = async () => { const x = await sante(); return x.sejoursEnCours > 0 && x.appareilsConnectes > x.sejoursEnCours; };
/** Attend une condition ; rend le temps écoulé, ou null au bout du délai (noté comme échec, sans arrêter la campagne). */
async function attendre(condition, delai = 45000) {
  const t = Date.now();
  while (Date.now() - t < delai) { try { if (await condition()) return Date.now() - t; } catch { /* poste arrêté */ } await dormir(200); }
  return null;
}
/** Alertes en cours dont la chambre n'est pas celle du séjour du patient : il ne doit jamais y en avoir. */
async function erreursAssociation(alertes) {
  const chambre = new Map((await lire('/api/sejours')).map((x) => [x.patientId, x.chambre]));
  return alertes.filter((a) => chambre.get(a.patientId) !== a.chambre).length;
}

(async () => {
  fs.mkdirSync(SORTIE, { recursive: true });
  psql('postgres', `DROP DATABASE IF EXISTS ${BASE}`); psql('postgres', `CREATE DATABASE ${BASE}`);
  const reglages = path.join(PRIVE, 'campagne.properties');
  fs.writeFileSync(reglages, Object.entries({
    'db.url': `jdbc:postgresql://localhost:5432/${BASE}?reWriteBatchedInserts=true`, 'db.chiffrement.fichierCle': `${PRIVE}/cle.key`,
    'web.comptes': `${PRIVE}/comptes.properties`, 'simulateur.regie.comptes': `${PRIVE}/admins.properties`,
    'reception.verifierIdentiteAppareil': false, 'simulateur.certificats': 'commun',
    'simulateur.nombreAppareils': LITS, 'simulateur.sejours.tauxOccupation': 1, 'simulateur.reanimation.litsReserves': 0, 'simulateur.pannesParLitEtParJour': 0, 'simulateur.probabiliteAnomalie': 0,
  }).map(([k, v]) => `${k}=${v}`).join('\n'));
  const mdp = crypto.randomBytes(12).toString('hex');
  for (const [id, fichier, role] of [['infirmier', 'comptes', 'infirmier'], ['admin', 'admins', 'admin']]) {
    execFileSync('java', ['-cp', CP, 'com.medmon.securite.OutilCompte', id, `${PRIVE}/${fichier}.properties`, role], { input: `${mdp}\n`, stdio: ['pipe', 'ignore', 'pipe'] });
  }
  let poste = lancer('com.medmon.app.Application', reglages, 'poste.log');
  await attendre(sante);
  const simulateur = lancer('com.medmon.simulateur.Simulateur', reglages, 'simulateur.log');
  debut = Date.now();
  const horloge = setInterval(async () => {
    const t = Date.now() - debut;
    try { const x = await sante(); releves.push([t, etape, 1, x.appareilsConnectes, x.mesuresRecues, x.mesuresEcrites, x.mesuresEnAttenteEcriture, x.mesuresAbandonnees, x.doublonsIgnores, x.mesuresTardives, x.incoherencesPatient, x.memoireUtiliseeMo, x.chargeCpuProcessus]); }
    catch { releves.push([t, etape, 0]); }
  }, 500);
  const resultats = [];
  const noter = (campagne, mesure, valeur) => { resultats.push({ campagne, mesure, valeur }); console.log(`${campagne} | ${mesure} | ${valeur}`); };

  try {
    // Quelques lits restent vides (sorties, ménage) : on compte les patients réellement admis, pas les lits.
    let precedent = -1; let stable = 0;
    await attendre(async () => { const n = (await sante()).appareilsConnectes; stable = n > 1 && n === precedent ? stable + 1 : 0; precedent = n; return stable >= 15; }, 120000);
    cPoste = await connecter(POSTE, 'infirmier', mdp); cRegie = await connecter(REGIE, 'admin', mdp);
    N = (await lire('/api/sejours')).length;
    noter('Démarrage', 'patients admis / connexions (dont le SIH)', `${N} / ${precedent} après ${s(Date.now() - debut - 3000)}`);
    await dormir(10000);

    etape = 'MET-02'; const a = await sante(); await dormir(30000); const b = await sante();
    noter('MET-02', 'mesures reçues par seconde', ((b.mesuresRecues - a.mesuresRecues) / 30).toFixed(0));
    noter('MET-02', 'ni écrites ni en attente (lot en cours d’écriture)', b.mesuresRecues - b.mesuresEcrites - b.mesuresEnAttenteEcriture - b.doublonsIgnores);

    etape = 'MET-10';
    const critiques = async () => (await lire('/api/alertes/actives')).filter((x) => x.type === 'FREQUENCE_CARDIAQUE' && x.gravite === 'CRITIQUE');
    const avant = (await critiques()).length; const t0 = Date.now();
    await regie('FC 200');
    const toutes = await attendre(async () => (await critiques()).length >= N, 30000);
    const levees = await critiques();
    const delais = levees.map((x) => x.debut - t0).sort((x, y) => x - y);
    noter('MET-10', 'alertes critiques en cours avant / après', `${avant} / ${levees.length} pour ${N} patients`);
    noter('MET-10', 'toutes lisibles sur le poste après la commande', toutes === null ? 'NON' : s(toutes));
    noter('MET-10', 'dernier dépassement de seuil après la commande', s(delais.at(-1)));
    noter('MET-10', 'patients avec deux alertes FC en cours', levees.length - new Set(levees.map((x) => x.patientId)).size);
    noter('MET-10', "erreurs d'association patient et chambre", await erreursAssociation(levees));
    noter('MET-10', 'ouvertes en base', psql(BASE, "SELECT count(*) FROM alerte WHERE fin IS NULL AND type='FREQUENCE_CARDIAQUE' AND gravite='CRITIQUE'"));
    await regie('normal');
    const fermees = await attendre(async () => (await critiques()).length === 0);
    noter('MET-10', 'toutes fermées après le retour à la normale', fermees === null ? 'NON' : s(fermees));
    await dormir(5000);

    etape = 'MET-06'; const c = await sante(); const t1 = Date.now();
    await regie('reseau coupe 20s');
    const perdus = async () => (await lire('/api/alertes/actives')).filter((x) => x.niveau === 'SIGNAL_PERDU');
    let maximum = 0; let revenus = null; const presents = c.sejoursEnCours;
    while (Date.now() - t1 < 50000) {
      const liste = await perdus(); maximum = Math.max(maximum, new Set(liste.map((x) => x.patientId)).size);
      if (Date.now() - t1 > 20000 && await tousBranches()) { revenus = Date.now() - t1 - 20000; break; }
      await dormir(200);
    }
    const plusDAlerte = await attendre(async () => (await perdus()).filter((x) => x.type === 'FREQUENCE_CARDIAQUE').length === 0);
    const d = await sante();
    noter('MET-06', 'patients signalés « signal perdu » pendant la coupure de 20 s', `${maximum} sur ${presents}`);
    noter('MET-06', 'tous reconnectés après le retour du réseau', revenus === null ? 'NON' : s(revenus));
    noter('MET-06', 'plus aucune perte de signal sur la FC ensuite', plusDAlerte === null ? 'NON' : s(plusDAlerte));
    noter('MET-06', 'doublons / en retard / mauvais patient', `${d.doublonsIgnores - c.doublonsIgnores} / ${d.mesuresTardives - c.mesuresTardives} / ${d.incoherencesPatient - c.incoherencesPatient}`);
    // Attendu : ce que les moniteurs auraient envoyé pendant leur absence (coupure et reconnexion), au débit de MET-02.
    const debit = (b.mesuresRecues - a.mesuresRecues) / 30;
    noter('MET-06', 'mesures perdues comptées / équivalent en secondes de débit normal', `${d.mesuresPerdues - c.mesuresPerdues} / ${s(1000 * (d.mesuresPerdues - c.mesuresPerdues) / debit)}`);
    noter('MET-02', 'mesures perdues sans incident', b.mesuresPerdues - a.mesuresPerdues);
    await dormir(10000);

    etape = 'MET-08'; const e = await sante();
    pg('stop'); await dormir(30000); const f = await sante(); const t3 = Date.now(); pg('start');
    const rattrape = await attendre(async () => { const x = await sante(); return x.mesuresEnAttenteEcriture < N * 5 && x.mesuresEcrites > f.mesuresRecues; });
    const finRattrapage = Date.now(); const g = await sante();
    noter('MET-08', 'mesures reçues pendant 30 s sans base', f.mesuresRecues - e.mesuresRecues);
    noter('MET-08', 'en attente à la fin de la panne', f.mesuresEnAttenteEcriture);
    noter('MET-08', 'abandonnées', g.mesuresAbandonnees - e.mesuresAbandonnees);
    noter('MET-08', 'retard rattrapé après la reprise', rattrape === null ? 'NON' : s(finRattrapage - t3));
    await dormir(10000);

    etape = 'MET-07'; const sejours = (await lire('/api/sejours')).length; const t2 = Date.now();
    await arreter(poste); const arret = Date.now() - t2;
    poste = lancer('com.medmon.app.Application', reglages, 'poste.log');
    const repond = await attendre(sante);
    const reconnectes = await attendre(async () => await tousBranches(), 120000);
    cPoste = await connecter(POSTE, 'infirmier', mdp);
    noter('MET-07', 'arrêt propre du poste (file écrite)', s(arret));
    noter('MET-07', 'le poste répond après relance', repond === null ? 'NON' : s(repond));
    noter('MET-07', 'puis tous les moniteurs reconnectés', reconnectes === null ? 'NON' : s(reconnectes));
    noter('MET-07', 'séjours avant / après', `${sejours} / ${(await lire('/api/sejours')).length}`);
    await dormir(15000); const h = await sante();
    noter('MET-07', 'doublons / mauvais patient', `${h.doublonsIgnores} / ${h.incoherencesPatient}`);
  } finally {
    clearInterval(horloge);
    await arreter(simulateur); await arreter(poste);
    psql('postgres', `DROP DATABASE IF EXISTS ${BASE}`);
    fs.rmSync(PRIVE, { recursive: true, force: true });
    fs.writeFileSync(path.join(SORTIE, `pannes-${LITS}.csv`), 'ms,etape,poste_repond,appareils,recues,ecrites,en_attente,abandonnees,doublons,tardives,mauvais_patient,memoire_mo,cpu\n' + releves.map((r) => r.join(',')).join('\n') + '\n');
    fs.writeFileSync(path.join(SORTIE, `pannes-${LITS}.md`), `| Campagne | Mesure | Résultat |\n| --- | --- | --- |\n${resultats.map((r) => `| ${r.campagne} | ${r.mesure} | ${r.valeur} |`).join('\n')}\n`);
  }
})().catch((e) => { console.error(e); process.exit(1); });
