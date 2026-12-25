/*
 * Parcours de test de bout en bout (A à Z) : la démonstration de la soutenance, vérifiée étape par étape.
 *
 * Lance le poste et le simulateur avec les réglages de deploiement/demo.properties, ouvre quatre écrans dans un vrai
 * navigateur (infirmier, médecin, administrateur, régie), déclenche tout depuis la régie comme pendant la démo, et
 * vérifie à chaque étape l'interface ET la base PostgreSQL. Enregistre un rapport, des captures et une vidéo montée
 * avec légendes et son : la vidéo de secours si la démonstration en direct ne marche pas.
 *
 * Tout est isolé : base « medmon_parcours » créée puis supprimée, comptes et clé de chiffrement jetables.
 *
 * Prérequis : `mvn package`, PostgreSQL démarré, Playwright installé, ports 8443, 8444 et 9443 libres. ffmpeg pour la vidéo.
 * Usage     : node e2e/parcours.js [dossierSortie]
 */
'use strict';

const { chromium } = require('playwright');
const { spawn, execFileSync } = require('child_process');
const crypto = require('crypto');
const fs = require('fs');
const net = require('net');
const path = require('path');
const tls = require('tls');
const { Montage, NAVIGATEUR, ECRAN } = require('./camera');

const RACINE = path.resolve(__dirname, '..');
const SORTIE = path.resolve(process.argv[2] || path.join(RACINE, 'target', 'parcours'));
const PRIVE = path.join(RACINE, 'target', 'parcours-prive');   // comptes et clé : jamais dans le dossier de sortie
const CLASSPATH = `${RACINE}/target/medical-monitoring.jar:${RACINE}/target/lib/*`;
const POSTE = 'https://localhost:8443/';
const REGIE = 'https://localhost:8444/';
const DB = { hote: 'localhost', base: 'medmon_parcours', utilisateur: 'medmon', motDePasse: 'medmon' };
const LITS = 12;

const resultats = [];
const erreursPage = [];
let numeroCapture = 0;
const pause = (ms) => new Promise((r) => setTimeout(r, ms));

// ------------------------------------------------------------------ outils

function psql(base, requete) {
  return execFileSync('psql', ['-h', DB.hote, '-U', DB.utilisateur, '-d', base, '-qtAc', requete],
    { env: { ...process.env, PGPASSWORD: DB.motDePasse }, stdio: ['ignore', 'pipe', 'pipe'] }).toString().trim();
}
const sql = (requete) => psql(DB.base, requete);

function lancerJava(classe, args, journal) {
  const p = spawn('java', ['-Dstdout.encoding=UTF-8', '-Dstderr.encoding=UTF-8', '-cp', CLASSPATH, classe, ...args],
    { cwd: RACINE, stdio: ['ignore', 'pipe', 'pipe'] });
  const flux = fs.createWriteStream(path.join(PRIVE, journal), { flags: 'a' });
  p.stdout.pipe(flux); p.stderr.pipe(flux);
  return p;
}

function arreter(p) {
  return new Promise((r) => {
    if (!p || p.exitCode !== null) return r();
    p.once('exit', r);
    p.kill('SIGTERM');
    setTimeout(() => { if (p.exitCode === null) p.kill('SIGKILL'); }, 5000).unref();
  });
}

async function attendre(cond, description, delaiMs = 15000) {
  const debut = Date.now();
  while (Date.now() - debut < delaiMs) {
    try { const v = await cond(); if (v) return v; } catch { /* pas encore prêt */ }
    await pause(200);
  }
  throw new Error(`délai dépassé (${delaiMs / 1000} s) : ${description}`);
}

function verifier(condition, message) { if (!condition) throw new Error(message); }

const portLibre = (port) => new Promise((ok) => {
  const s = net.connect(port, 'localhost');
  s.once('connect', () => { s.destroy(); ok(false); });
  s.once('error', () => ok(true));
});

/** Une étape qui échoue n'arrête pas le parcours : les suivantes disent si le reste marche. */
async function etape(nom, fn) {
  const debut = Date.now();
  process.stdout.write(`• ${nom} … `);
  try {
    const detail = await fn() || '';
    resultats.push({ nom, ok: true, ms: Date.now() - debut, detail });
    console.log(`OK${detail ? ` (${detail})` : ''}`);
  } catch (e) {
    resultats.push({ nom, ok: false, ms: Date.now() - debut, detail: e.message.split('\n')[0] });
    console.log(`ÉCHEC : ${e.message}`);
  }
}

async function capture(page, nom) {
  await page.screenshot({ path: path.join(SORTIE, `${String(++numeroCapture).padStart(2, '0')}-${nom}.png`) });
}

/** Rend le pointeur visible dans la vidéo : l'image envoyée par le navigateur ne contient pas la souris. */
const pointeur = () => addEventListener('DOMContentLoaded', () => {
  const p = document.createElement('div');
  Object.assign(p.style, { position: 'fixed', left: '-60px', top: '0', width: '26px', height: '26px', margin: '-13px', zIndex: 99999,
    border: '3px solid #ffd54a', borderRadius: '50%', pointerEvents: 'none', transition: 'transform .15s, background .15s' });
  document.documentElement.append(p);
  addEventListener('mousemove', (e) => { p.style.left = `${e.clientX}px`; p.style.top = `${e.clientY}px`; }, true);
  addEventListener('mousedown', () => { p.style.transform = 'scale(.6)'; p.style.background = 'rgba(255,213,74,.6)'; }, true);
  addEventListener('mouseup', () => setTimeout(() => { p.style.transform = ''; p.style.background = ''; }, 200), true);
});

/** Clic avec déplacement visible de la souris. */
async function cliquer(page, cible) {
  const l = typeof cible === 'string' ? page.locator(cible).first() : cible;
  await l.scrollIntoViewIfNeeded();
  const b = await l.boundingBox();
  if (b) await page.mouse.move(b.x + b.width / 2, b.y + b.height / 2, { steps: 12 });
  await pause(350);
  await l.click();
}

// ------------------------------------------------------------------ préparation

function preparer() {
  fs.rmSync(PRIVE, { recursive: true, force: true });
  fs.mkdirSync(PRIVE, { recursive: true, mode: 0o700 });
  fs.mkdirSync(SORTIE, { recursive: true });
  if (!fs.existsSync(path.join(RACINE, 'certs/appareils/SIH.p12'))
      || !fs.existsSync(path.join(RACINE, `certs/appareils/APP-${100 + LITS}.p12`))) {
    execFileSync('./scripts/generer-certificat.sh', [String(LITS)], { cwd: RACINE, stdio: 'inherit' });
  }
  psql('postgres', `DROP DATABASE IF EXISTS ${DB.base}`);
  psql('postgres', `CREATE DATABASE ${DB.base}`);

  const reglages = path.join(PRIVE, 'parcours.properties');
  fs.writeFileSync(reglages, `${fs.readFileSync(path.join(RACINE, 'deploiement/demo.properties'), 'utf8')}
simulateur.nombreAppareils=${LITS}
simulateur.probabiliteAnomalie=0
db.url=jdbc:postgresql://${DB.hote}:5432/${DB.base}
db.utilisateur=${DB.utilisateur}
db.motdepasse=${DB.motDePasse}
db.chiffrement.fichierCle=${PRIVE}/cle.key
web.comptes=${PRIVE}/comptes.properties
simulateur.regie.comptes=${PRIVE}/admins.properties
`);
  const mdp = {};
  for (const [id, fichier, role] of [['infirmier', 'comptes', 'infirmier'], ['medecin', 'comptes', 'medecin'],
    ['admin', 'comptes', 'admin'], ['admin', 'admins', 'admin']]) {
    const m = crypto.randomBytes(12).toString('hex');
    execFileSync('java', ['-cp', CLASSPATH, 'com.medmon.securite.OutilCompte', id, `${PRIVE}/${fichier}.properties`, role],
      { input: `${m}\n`, stdio: ['pipe', 'ignore', 'pipe'] });
    mdp[`${fichier}.${id}`] = m;
  }
  return { reglages, mdp };
}

// ------------------------------------------------------------------ parcours

(async () => {
  const debutParcours = Date.now();
  try { psql('postgres', 'SELECT 1'); } catch (e) {
    console.error('PostgreSQL injoignable (docker compose -f docker-compose.dev.yml up -d ?) :', e.message);
    process.exit(2);
  }
  for (const port of [8443, 8444, 9443]) {
    if (!await portLibre(port)) { console.error(`Le port ${port} est déjà pris : arrêter d'abord le poste ou le simulateur.`); process.exit(2); }
  }
  const { reglages, mdp } = preparer();
  let poste = lancerJava('com.medmon.app.Application', [reglages], 'poste.log');
  let simulateur = null;
  const navigateur = await chromium.launch({ ...NAVIGATEUR, handleSIGINT: false, handleSIGTERM: false });
  const montage = new Montage(SORTIE);
  const nettoyer = async () => {
    await navigateur.close().catch(() => {});
    await arreter(simulateur);
    await arreter(poste);
    try { psql('postgres', `DROP DATABASE IF EXISTS ${DB.base}`); } catch { /* base encore occupée : sans gravité */ }
    fs.rmSync(PRIVE, { recursive: true, force: true });
  };
  for (const signal of ['SIGINT', 'SIGTERM']) process.once(signal, () => nettoyer().finally(() => process.exit(130)));

  async function ecran(url) {
    const contexte = await navigateur.newContext({ ...ECRAN,
      ignoreHTTPSErrors: true, locale: 'fr-FR', timezoneId: 'Europe/Paris' });
    await contexte.addInitScript(pointeur);
    const page = await contexte.newPage();
    page.on('console', (m) => { if (m.type() === 'error') erreursPage.push(m.text()); });
    page.on('pageerror', (e) => erreursPage.push(`JS : ${e.message}`));
    await attendre(async () => { await page.goto(url, { timeout: 2000 }); return true; }, `${url} accessible`, 25000);
    await montage.suivre(page);
    return page;
  }
  async function connecter(page, identifiant, motDePasse) {
    await page.fill('#identifiant', identifiant);
    await page.fill('#motdepasse', motDePasse);
    await pause(400);
    await cliquer(page, 'button[type=submit]');
    await page.waitForURL((u) => !u.pathname.includes('connexion'), { timeout: 10000 });
  }

  const sons = new Map();   // heure → alarme jouée par l'écran de l'infirmier (la page les oublie si elle est rechargée)
  const releverSons = async () => {
    for (const x of await inf.evaluate(() => window.medmonSons || [])) sons.set(x.a, x);
  };
  let inf, med, adm, reg, A, B, C, D;   // écrans, puis les patients de l'histoire
  // Délai court : la page peut changer pendant qu'on cherche un élément (retour à la connexion) ; attendre() réessaie.
  const texte = (p, sel) => p.locator(sel).first().innerText({ timeout: 2000 });
  const carte = (p, x) => p.locator(`.carte[data-chambre="${x.chambre}"]`);
  const classes = (p, x) => carte(p, x).getAttribute('class');
  const etatRegie = () => reg.evaluate(() => fetch('/api/etat').then((r) => r.json()));
  const sante = () => inf.evaluate(() => fetch('/api/sante').then((r) => r.json()));
  const alertes = (x, suite = '') => Number(sql(`SELECT count(*) FROM alerte WHERE patient_id='${x.patient}' ${suite}`));
  const parametre = (nom) => reg.locator('.param', { hasText: nom });

  /** Dans la régie : affiche ce patient et l'onglet voulu. */
  async function piloter(x, onglet = 'patient') {
    await cliquer(reg, reg.locator('.carte-patient', { hasText: x.appareil }).locator('.nom'));
    await cliquer(reg, `[data-onglet="${onglet}"]`);
  }
  async function consigne(nom, valeur) {
    const l = parametre(nom);
    await l.locator('select').selectOption('0');
    await l.locator('input[type=number]').fill(String(valeur));
    await cliquer(reg, l.getByRole('button', { name: 'Appliquer' }));
  }
  async function scenario(titre) {
    const s = reg.locator('.scenario', { hasText: titre }).first();
    await cliquer(reg, s.getByRole('button', { name: 'Lancer sur la cible' }));
  }

  try {
    await etape('1. Sans connexion : aucune donnée, la page renvoie au formulaire', async () => {
      inf = await ecran(POSTE);
      montage.antenne(inf, 'Le poste de surveillance : connexion de l’infirmier');
      verifier(inf.url().includes('connexion'), `page ouverte sans session : ${inf.url()}`);
      const statut = await inf.evaluate(() => fetch('/api/sejours').then((r) => r.status));
      verifier(statut === 401, `/api/sejours sans session : HTTP ${statut}`);
      await capture(inf, 'connexion');
      await pause(1200);
      await connecter(inf, 'infirmier', mdp['comptes.infirmier']);
      await attendre(async () => (await texte(inf, '#connexion')).includes('Temps réel'), 'indicateur « Temps réel »');
      montage.coupe();
      return '401 sur l’API, puis « Temps réel » une fois connecté';
    });

    await etape('2. TLS mutuel : une connexion sans certificat d’appareil est refusée', async () => {
      const refus = await new Promise((ok) => {
        const s = tls.connect({ host: 'localhost', port: 9443, rejectUnauthorized: false }, () => s.write('CECI\n'));
        s.once('error', (e) => ok(e.code || e.message));
        s.once('close', () => ok('connexion fermée'));
        setTimeout(() => { s.destroy(); ok(null); }, 5000).unref();
      });
      verifier(refus, 'la connexion est restée ouverte');
      return refus;
    });

    await etape('3. Les appareils se connectent, chaque patient admis a sa carte', async () => {
      simulateur = lancerJava('com.medmon.simulateur.Simulateur', [reglages], 'simulateur.log');
      montage.antenne(inf, 'Les moniteurs se connectent en TLS mutuel : les patients apparaissent');
      await attendre(async () => (await inf.locator('.carte').count()) >= 6, 'cartes', 20000);
      await attendre(async () => (await sante()).appareilsConnectes > (await inf.locator('.carte').count()), 'appareils et SIH connectés');
      await pause(6000);
      const cartes = await inf.locator('.carte').count();
      const sejours = Number(sql('SELECT count(*) FROM sejour WHERE sortie IS NULL'));
      verifier(cartes === sejours, `${cartes} cartes, ${sejours} séjours en base`);
      const clair = sql('SELECT nom FROM patient LIMIT 1');
      const affiches = await inf.locator('.carte').allInnerTexts();
      verifier(!affiches.some((t) => t.toUpperCase().includes(clair.toUpperCase())), 'nom lisible en base');
      await capture(inf, 'vue-ensemble');
      montage.coupe();
      return `${cartes} patients, noms chiffrés en base`;
    });

    await etape('4. La régie : comptes séparés, mêmes seuils que le poste pour chaque patient', async () => {
      reg = await ecran(REGIE);
      montage.antenne(reg, 'La régie : le panneau qui pilote les patients simulés (compte séparé)');
      await connecter(reg, 'admin', mdp['admins.admin']);
      await reg.locator('.carte-patient').first().waitFor();
      const presents = (await etatRegie()).patients.filter((p) => !p.enVeille);
      // A : saturation normale plus basse que d'habitude (BPCO...) ; les autres : patients quelconques.
      A = presents.find((p) => p.parametres.some((x) => x.type === 'SATURATION_OXYGENE' && x.seuil?.adapte && x.seuil.min <= 90));
      verifier(A, 'aucun patient avec une saturation adaptée');
      [B, C, D] = presents.filter((p) => p !== A);
      const s = A.parametres.find((x) => x.type === 'SATURATION_OXYGENE').seuil;
      montage.antenne(reg, `Chambre ${A.chambre}, ${A.pathologie} : seuils adaptés, saturation normale dès ${s.min} %`);
      await piloter(A);
      await parametre('Saturation').scrollIntoViewIfNeeded();
      verifier((await parametre('Saturation').innerText()).includes('adaptés'), 'mention « seuils adaptés » absente');
      verifier((await carte(inf, A).innerText()).includes(`${s.min}–`), `le poste n'affiche pas ${s.min} pour la chambre ${A.chambre}`);
      await capture(reg, 'regie-seuils-adaptes');
      await pause(3000);
      return `${A.pathologie}, SpO2 normale dès ${s.min} % dans la régie et sur le poste`;
    });

    await etape('5. 90 % de saturation : normal pour ce patient, aucune alerte', async () => {
      montage.antenne(reg, 'On impose 90 % : ce serait critique pour un autre patient');
      await consigne('Saturation', 90);
      await pause(1500);
      montage.antenne(inf, 'Sur le poste : 90 % reste vert, aucune alerte inutile');
      await carte(inf, A).scrollIntoViewIfNeeded();
      await pause(13000);
      verifier(alertes(A) === 0, `${alertes(A)} alerte(s) en base`);
      verifier(!/HAUTE|BASSE/.test(await classes(inf, A)), 'carte en alerte');
      await capture(inf, 'pas-d-alerte-a-90');
      montage.coupe();
      return 'aucune alerte après 13 s (confirmation : 10 s au plus)';
    });

    await etape('6. Fausse alerte : l’oxymètre bouge, le poste ne sonne pas', async () => {
      montage.antenne(reg, 'Fausse alerte : l’oxymètre se déplace, 72 % pendant 2 secondes');
      await piloter(B, 'scenarios');
      await scenario('Oxymètre déplacé');
      montage.antenne(inf, `Chambre ${B.chambre} : la chute est trop brève pour être vraie, pas d’alarme`);
      await carte(inf, B).scrollIntoViewIfNeeded();
      await pause(7000);
      verifier(alertes(B) === 0, 'une alerte a été levée');
      montage.coupe();
      return 'aucune alerte';
    });

    let debutAlerte;
    await etape('7. Vraie urgence : alerte critique à l’écran, au son et en base', async () => {
      montage.antenne(reg, `Vraie urgence : la saturation de la chambre ${A.chambre} tombe à 78 %`);
      await piloter(A);
      await consigne('Saturation', 78);
      montage.antenne(inf, 'Le poste confirme en 3 secondes, puis sonne');
      await inf.evaluate(() => scrollTo({ top: 0 }));
      await attendre(async () => (await classes(inf, A)).includes('BASSE'), 'carte en alerte', 8000);
      debutAlerte = Date.now();
      // La carte change dès l'événement ; la barre suit à l'image suivante, ou 250 ms après son dernier changement (rendu.js).
      // Une seconde laisse passer ce délai voulu et fait échouer l'étape si la barre est vraiment en retard.
      await attendre(async () => (await texte(inf, '#urgence')).includes(A.chambre), 'chambre dans la barre d’alerte', 1000);
      await attendre(() => inf.evaluate(() => window.medmonSons.some((s) => s.motif === 'critique')), 'alarme sonore', 3000);
      const base = await attendre(() => sql(`SELECT gravite || ' ' || niveau FROM alerte WHERE patient_id='${A.patient}' AND fin IS NULL`), 'alerte en base');
      verifier(base === 'CRITIQUE BASSE', `base : ${base}`);
      await pause(5000);
      await capture(inf, 'alerte-critique');
      montage.coupe();
      return `${base} en base, alarme sonore jouée`;
    });

    await etape('8. Personne ne répond : rappel, puis appel du médecin', async () => {
      med = await ecran(POSTE);
      await connecter(med, 'medecin', mdp['comptes.medecin']);
      await attendre(async () => (await texte(inf, '#urgence')).includes('sans réponse'), 'rappel dans la barre d’alerte', 30000);
      const rappel = Math.round((Date.now() - debutAlerte) / 1000);
      montage.antenne(inf, 'Personne n’acquitte : rappel, l’alarme insiste');
      await pause(5000);
      montage.coupe();
      await attendre(() => med.locator('#appel-medecin').isVisible(), 'appel du médecin', 35000);
      const appel = Math.round((Date.now() - debutAlerte) / 1000);
      montage.antenne(med, 'Toujours personne : le médecin est appelé sur son écran');
      await pause(4000);
      await capture(med, 'medecin-appele');
      const n = Number(sql("SELECT count(*) FROM journal_audit WHERE action='ESCALADE'"));
      verifier(n === 2, `${n} escalades au journal d'audit`);
      verifier((await texte(med, '#appel-titre')).includes('Vous êtes appelé'), 'le message ne s’adresse pas au médecin');
      return `rappel après ${rappel} s, médecin après ${appel} s, 2 lignes au journal d’audit`;
    });

    await etape('9. Le médecin ouvre le dossier et acquitte : l’alarme s’arrête partout', async () => {
      await cliquer(med, '#appel-ouvrir');
      await med.locator('#detail-acquitter').waitFor();
      montage.antenne(med, 'Le dossier du patient : motif, antécédents, constantes');
      await pause(3000);
      await capture(med, 'dossier');
      await cliquer(med, '#detail-acquitter');
      await attendre(() => sql(`SELECT acquittee_par FROM alerte WHERE patient_id='${A.patient}' AND fin IS NULL`) === 'medecin', 'acquittement en base');
      await attendre(async () => (await classes(inf, A)).includes('acquittee'), 'carte acquittée chez l’infirmier', 5000);
      verifier(!await inf.locator('#appel-medecin').isVisible(), 'appel encore affiché chez l’infirmier');
      const sons = await inf.evaluate(() => window.medmonSons.length);
      await pause(6500);
      verifier(await inf.evaluate(() => window.medmonSons.length) === sons, 'l’alarme sonne encore après l’acquittement');
      return 'acquittée par « medecin » en base, silence sur l’autre écran';
    });

    await etape('10. Courbe du patient et export HL7 FHIR, réservé au médecin', async () => {
      montage.antenne(med, 'La courbe de la saturation, avec la plage normale de ce patient');
      await cliquer(med, med.locator('#detail-valeurs button', { hasText: 'Saturation' }));
      await med.locator('#detail-canvas').scrollIntoViewIfNeeded();
      await pause(3500);
      await capture(med, 'courbe');
      montage.antenne(med, 'ECG et pouls en direct, simulés par le moniteur');
      await med.locator('#ondes').scrollIntoViewIfNeeded();
      const encre = (id) => med.evaluate((c) => {
        const t = document.getElementById(c);
        return t.getContext('2d').getImageData(0, 0, t.width, t.height).data.reduce((n, v, i) => n + (i % 4 === 3 && v > 0 ? 1 : 0), 0);
      }, id);
      await attendre(async () => await encre('onde-ecg') > 300 && await encre('onde-pouls') > 300, 'tracés ECG et pouls', 10000);
      await pause(3000);
      await capture(med, 'ecg');
      montage.antenne(med, 'Export pour un autre logiciel de l’hôpital : HL7 FHIR ou HL7 v2');
      await med.locator('#detail-exports').scrollIntoViewIfNeeded();
      await pause(1000);
      const telechargement = med.waitForEvent('download');
      await cliquer(med, '#export-fhir');
      const fhir = JSON.parse(fs.readFileSync(await (await telechargement).path(), 'utf8'));
      verifier(fhir.resourceType === 'Bundle' && fhir.entry.length >= 3, 'ressource FHIR inattendue');
      const statut = await inf.evaluate((ipp) => fetch(`/fhir/Patient/${ipp}`).then((r) => r.status), A.patient);
      verifier(statut === 403, `export par l'infirmier : HTTP ${statut}`);
      const pdf = med.waitForEvent('download');
      await cliquer(med, '#export-pdf');
      const bilan = fs.readFileSync(await (await pdf).path());
      verifier(bilan.subarray(0, 5).toString() === '%PDF-' && bilan.length > 2000, 'bilan PDF inattendu');
      await pause(2000);
      await med.keyboard.press('Escape');
      montage.coupe();
      return `Bundle de ${fhir.entry.length} ressources ; infirmier : 403`;
    });

    await etape('11. Retour à la normale : l’alerte se ferme toute seule', async () => {
      await piloter(A);
      await cliquer(reg, parametre('Saturation').getByRole('button', { name: 'Auto' }));
      await attendre(async () => !(await classes(inf, A)).includes('BASSE'), 'carte normale', 40000);
      await attendre(() => alertes(A, 'AND fin IS NULL') === 0, 'alerte fermée en base');
      return 'fermée à l’écran et en base';
    });

    await etape('11 bis. Le médecin règle un seuil : l’infirmier le voit, la base le garde, l’alerte suit', async () => {
      const ligne = (p) => p.locator('#seuils-liste .seuil[data-type="FREQUENCE_CARDIAQUE"]');
      const reglages = () => Number(sql('SELECT count(*) FROM reglage_seuil'));
      const ouvertes = () => alertes(B, "AND type='FREQUENCE_CARDIAQUE' AND fin IS NULL");
      await cliquer(inf, carte(inf, B));
      await ligne(inf).waitFor();
      verifier(await inf.locator('.regler:visible').count() === 0, 'l’infirmier peut régler un seuil');
      await inf.keyboard.press('Escape');
      const fc = await med.evaluate((ipp) => fetch('/api/dernieres').then((r) => r.json())
        .then((l) => l.find((m) => m.patientId === ipp && m.type === 'FREQUENCE_CARDIAQUE').valeur), B.patient);
      await cliquer(med, carte(med, B));
      montage.antenne(med, 'Le médecin règle les seuils d’alerte de ce patient');
      await cliquer(med, ligne(med).locator('.regler'));
      await med.fill('.reglage [name=min]', '200');
      await attendre(() => med.locator('.reglage-erreur').isVisible(), 'saisie incohérente signalée', 2000);
      verifier(await med.locator('.reglage [type=submit]').isDisabled(), 'une saisie incohérente peut être envoyée');
      // Plage de 10 bpm juste au-dessus de la valeur actuelle : l'alerte doit s'ouvrir sans que le patient change.
      const min = Math.round(fc) + 15;
      await med.fill('.reglage [name=min]', String(min));
      await med.fill('.reglage [name=max]', String(min + 10));
      verifier((await texte(med, '.reglage-essai')).includes('une alerte'), 'l’essai n’annonce pas l’alerte');
      await capture(med, 'reglage-seuil');
      await pause(1500);
      await cliquer(med, '.reglage [type=submit]');
      await attendre(async () => (await ligne(med).innerText()).includes('Réglé par medecin'), 'réglage affiché', 5000);
      verifier(reglages() === 1, `${reglages()} réglage(s) en base`);
      await attendre(async () => (await carte(inf, B).innerText()).includes(`${min}–${min + 10}`), 'nouveau seuil sur la carte de l’infirmier', 5000);
      await attendre(() => ouvertes() === 1, 'alerte selon le nouveau seuil', 25000);
      montage.antenne(inf, 'L’écran de l’infirmier suit tout de suite');
      await carte(inf, B).scrollIntoViewIfNeeded();
      await pause(2500);
      montage.coupe();
      await cliquer(med, ligne(med).locator('.regler'));
      await cliquer(med, '.reglage .retablir');
      await attendre(() => reglages() === 0, 'retour aux seuils de la pathologie', 5000);
      await attendre(() => ouvertes() === 0, 'alerte fermée', 40000);
      await med.keyboard.press('Escape');
      verifier(Number(sql("SELECT count(*) FROM journal_audit WHERE action='REGLAGE_SEUIL' AND utilisateur='medecin'")) === 2, 'réglages absents du journal d’audit');
      return `FC ${Math.round(fc)}, plage réglée ${min}–${min + 10} : alerte, puis retour`;
    });

    await etape('11 ter. Le médecin règle un seuil pour tout le service : patients touchés annoncés, tous les écrans suivent', async () => {
      const type = 'TEMPERATURE', ligne = (p) => p.locator(`#seuils-service-liste .seuil[data-type="${type}"]`);
      const enBase = () => Number(sql("SELECT count(*) FROM reglage_seuil WHERE sejour_id='*'"));
      const seuilsPatients = () => med.evaluate((t) => fetch('/api/sejours').then((r) => r.json()).then((l) => l.map((s) => s.seuils[t].max)), type);
      await inf.click('.menu a[data-vue="seuils-service"]');
      await ligne(inf).waitFor();
      verifier(await inf.locator('#seuils-service-liste .regler:visible').count() === 0, 'l’infirmier peut régler le service');
      montage.antenne(med, 'Le médecin règle un seuil pour tout le service');
      await cliquer(med, '.menu a[data-vue="seuils-service"]');
      const avant = await seuilsPatients();
      await cliquer(med, ligne(med).locator('.regler'));
      verifier(await med.locator('.reglage [type=submit]').isDisabled(), 'enregistrement possible sans changement');
      await med.fill('.reglage [name=max]', '38,2');
      await attendre(async () => (await texte(med, '.reglage-essai')).includes('de seuil'), 'patients touchés annoncés', 5000);
      const annonce = await texte(med, '.reglage-essai');
      await capture(med, 'seuils-service');
      await pause(1500);
      verifier(enBase() === 0, 'l’essai a écrit en base');
      await cliquer(med, '.reglage [type=submit]');
      await attendre(async () => (await ligne(inf).innerText()).includes('plus de 38,2'), 'nouveau seuil sur l’écran de l’infirmier', 5000);
      const changes = (await seuilsPatients()).filter((v, i) => v !== avant[i]).length;
      verifier(changes > 0 && annonce.startsWith(`${changes} patient`), `annoncé « ${annonce} », ${changes} changé(s)`);
      verifier(enBase() === 1, 'seuil du service absent de la base');
      await cliquer(med, ligne(med).locator('.regler'));
      await cliquer(med, '.reglage .retablir');
      await attendre(() => med.locator('.reglage [type=submit]').isEnabled(), 'effet du retour calculé', 5000);
      await cliquer(med, '.reglage [type=submit]');
      await attendre(() => enBase() === 0, 'retour à la configuration', 5000);
      verifier(JSON.stringify(await seuilsPatients()) === JSON.stringify(avant), 'des seuils ne sont pas revenus');
      for (const p of [med, inf]) await p.click('.menu a[data-vue="ensemble"]');
      return `${changes} patient(s) changés sur ${avant.length}, comme annoncé, puis retour`;
    });

    await etape('12. Arrêt cardiaque : plusieurs alertes critiques, l’infirmier prend en charge', async () => {
      montage.antenne(reg, `Scénario de la bibliothèque : arrêt cardiaque, chambre ${C.chambre}`);
      await piloter(C, 'scenarios');
      await scenario('Arrêt cardiaque (décès)');
      await pause(1200);
      montage.antenne(inf, 'La fréquence s’emballe, puis tombe à zéro');
      await inf.evaluate(() => scrollTo({ top: 0 }));
      await carte(inf, C).scrollIntoViewIfNeeded();
      await attendre(() => alertes(C, "AND gravite='CRITIQUE' AND type='FREQUENCE_CARDIAQUE' AND niveau='BASSE' AND fin IS NULL") === 1, 'asystolie en base', 25000);
      await attendre(() => alertes(C, "AND gravite='CRITIQUE' AND fin IS NULL") >= 3, 'FC, SpO2 et FR critiques', 20000);
      await capture(inf, 'arret-cardiaque');
      await cliquer(inf, carte(inf, C));
      montage.antenne(inf, 'L’infirmier ouvre le patient et acquitte');
      await pause(1000);
      await cliquer(inf, '#detail-acquitter');
      await attendre(() => alertes(C, "AND acquittee_par='infirmier'") >= 1, 'acquittement en base');
      await pause(1500);
      await inf.keyboard.press('Escape');
      montage.coupe();
      return `${alertes(C)} alertes en base, ${alertes(C, "AND acquittee_par='infirmier'")} acquittée(s) par « infirmier »`;
    });

    await etape('13. Attaques : trames corrompues et usurpation rejetées sans déranger les soignants', async () => {
      const avant = await sante();
      montage.antenne(reg, 'Attaque : un appareil se fait passer pour un autre');
      await piloter(D, 'scenarios');
      await scenario('se faire passer pour un autre appareil');
      await scenario('Trames corrompues');
      await pause(1500);
      montage.coupe();
      await attendre(async () => (await sante()).usurpationsRefusees >= avant.usurpationsRefusees + 2, 'usurpations refusées');
      const apres = await attendre(async () => { const s = await sante(); return s.lignesRejetees >= avant.lignesRejetees + 5 && s; }, 'lignes rejetées');
      verifier(alertes(D) === 0, 'une alerte a été levée');
      return `${apres.usurpationsRefusees} usurpations et ${apres.lignesRejetees} lignes refusées, aucune alerte`;
    });

    await etape('14. Coupure réseau d’un appareil : « signal perdu », puis reprise', async () => {
      montage.antenne(reg, `Panne : le réseau de la chambre ${D.chambre} est coupé`);
      await cliquer(reg, '[data-onglet="patient"]');
      await cliquer(reg, '[data-script="reseau coupe"]');
      await pause(800);
      montage.coupe();
      await attendre(() => alertes(D, "AND niveau='SIGNAL_PERDU' AND fin IS NULL") >= 1, 'SIGNAL_PERDU en base', 20000);
      montage.antenne(inf, 'Le poste signale l’appareil muet : ne rien recevoir est aussi une alerte');
      await carte(inf, D).scrollIntoViewIfNeeded();
      await pause(4000);
      await capture(inf, 'signal-perdu');
      montage.coupe();
      await cliquer(reg, '[data-script="reseau retabli"]');
      await attendre(() => alertes(D, "AND niveau='SIGNAL_PERDU' AND type='FREQUENCE_CARDIAQUE' AND fin IS NULL") === 0, 'signal retrouvé', 25000);
      return 'alerte technique ouverte puis fermée à la reconnexion';
    });

    await etape('14 bis. Transfert pendant une alerte : le patient, ses alertes et son dossier changent de chambre', async () => {
      const ancienne = C.chambre;
      const ancienAppareil = C.appareil;
      const ouvertes = alertes(C, "AND fin IS NULL AND niveau='BASSE'");
      verifier(ouvertes >= 1, 'aucune alerte ouverte avant le transfert');
      const e = await etatRegie();
      const service = e.patients.find((x) => x.appareil === C.appareil).unite;
      const partant = e.patients.filter((x) => !x.enVeille && x.unite === service && ![A, B, C, D].some((y) => y.appareil === x.appareil)).pop();
      montage.antenne(reg, `Transfert : la chambre ${partant.chambre} se libère, le patient de la chambre ${ancienne} y va`);
      const tuile = (x) => reg.locator('.carte-patient', { hasText: x.appareil });
      await cliquer(reg, tuile(partant).getByRole('button', { name: 'Faire sortir' }));
      await attendre(async () => (await inf.locator(`.carte[data-chambre="${partant.chambre}"]`).count()) === 0, 'lit libéré à l’écran');
      await attendre(() => tuile(C).getByRole('button', { name: 'Transférer' }).isVisible(), 'bouton de transfert');
      await cliquer(reg, tuile(C).getByRole('button', { name: 'Transférer' }));
      await attendre(async () => (await carte(inf, partant).count()) === 1, 'carte dans la nouvelle chambre');
      await attendre(async () => (await carte(inf, { chambre: ancienne }).count()) === 0, 'ancienne carte retirée');
      C = { ...C, chambre: partant.chambre, appareil: partant.appareil };
      await attendre(async () => (await classes(inf, C)).includes('BASSE'), 'alerte visible sur la nouvelle carte', 10000);
      montage.antenne(inf, 'La carte et ses alertes ont suivi le patient ; le dossier garde son parcours');
      await cliquer(inf, carte(inf, C));
      const parcours = await attendre(() => texte(inf, '#detail-identite .parcours'), 'parcours dans le dossier');
      verifier(parcours.includes(ancienne) && parcours.includes(C.chambre), `parcours : ${parcours}`);
      await inf.locator('#detail-identite .parcours').scrollIntoViewIfNeeded();
      await pause(2500);
      await capture(inf, 'transfert');
      await inf.keyboard.press('Escape');
      montage.coupe();
      const place = sql(`SELECT chambre || ' ' || appareil_id FROM sejour WHERE ipp='${C.patient}' AND sortie IS NULL`);
      verifier(place === `${C.chambre} ${C.appareil}`, `base : ${place}`);
      verifier(alertes(C, `AND fin IS NULL AND niveau='BASSE' AND chambre='${ancienne}'`) === 0, 'alerte restée dans l’ancienne chambre');
      return `chambre ${ancienne} (${ancienAppareil}) vers ${C.chambre} (${C.appareil}), ${ouvertes} alerte(s) ouverte(s) déplacée(s)`;
    });

    await etape('14 ter. Sortie perdue : le deuxième patient est refusé sur le lit occupé, l’infirmier libère le lit ; état des moniteurs', async () => {
      const e = await etatRegie();
      const lit = e.patients.find((x) => !x.enVeille && ![A, B, C, D].some((y) => y.appareil === x.appareil));
      const tuile = reg.locator('.carte-patient', { hasText: lit.appareil });
      montage.antenne(reg, `Le patient de la chambre ${lit.chambre} part, mais le message de sortie se perd`);
      await reg.selectOption('#motif-sortie', 'SORTIE_NON_TRANSMISE');
      await cliquer(reg, tuile.getByRole('button', { name: 'Faire sortir' }));
      await attendre(() => tuile.getByRole('button', { name: 'Admettre un patient' }).isVisible(), 'lit vide dans la régie');
      await cliquer(reg, tuile.getByRole('button', { name: 'Admettre un patient' }));
      await reg.selectOption('#motif-sortie', 'RETOUR_DOMICILE');
      await attendre(() => inf.locator('#lits-refus').isVisible(), 'bandeau du lit occupé');
      const bandeau = await texte(inf, '#lits-refus');
      verifier(bandeau.includes(lit.chambre) && bandeau.includes('déjà occupé'), bandeau);
      const enCours = () => Number(sql(`SELECT count(*) FROM sejour WHERE chambre='${lit.chambre}' AND sortie IS NULL`));
      verifier(enCours() === 1, 'un seul séjour en cours dans le lit');
      montage.antenne(inf, 'Lit déjà occupé : l’admission attend, les deux patients restent surveillés');
      await pause(3000);
      await capture(inf, 'lit-occupe');
      await cliquer(inf, '.menu a[data-vue="moniteurs"]');
      await attendre(async () => (await inf.locator('.moniteurs tbody tr').count()) >= e.patients.filter((p) => !p.enVeille).length, 'liste des moniteurs');
      montage.antenne(inf, 'Chaque moniteur a un état : disponible, associé, connecté, déconnecté ou en panne');
      await pause(3000);
      await capture(inf, 'moniteurs');
      const etats = await inf.locator('.etat-moniteur').allTextContents();
      verifier(etats.includes('Connecté') && etats.includes('Disponible'), `états : ${etats}`);
      await cliquer(inf, '.lit-refus .bouton');
      await cliquer(inf, '#liberer-oui');
      await attendre(() => inf.locator('#lits-refus').isHidden(), 'bandeau retiré');
      await cliquer(inf, '.menu a[data-vue="ensemble"]');
      await attendre(async () => !(await classes(inf, lit)).includes('non-identifie'), 'nouveau patient identifié');
      await pause(1500);
      montage.coupe();
      verifier(enCours() === 1, 'un seul séjour après libération');
      verifier(Number(sql("SELECT count(*) FROM journal_audit WHERE action='LIT_LIBERE' AND utilisateur='infirmier'")) === 1, 'audit LIT_LIBERE');
      return `chambre ${lit.chambre} : refusé, libéré par l’infirmier ; moniteurs : ${etats.join(', ')}`;
    });

    await etape('14 quater. Deux services : un patient de l’USC est transféré en réanimation, l’écran se filtre par service', async () => {
      const avant = (await etatRegie()).patients;
      const libre = (x) => ![A, B, C, D].some((y) => y.appareil === x.appareil);
      const x = avant.filter((p) => p.unite === 'USC' && !p.enVeille).sort((a, b) => libre(b) - libre(a))[0];
      montage.antenne(reg, `Le patient de la chambre ${x.chambre} (USC) part en réanimation, où un lit est gardé libre`);
      await cliquer(reg, reg.locator('.carte-patient', { hasText: x.appareil }).getByRole('button', { name: 'En réanimation' }));
      const place = await attendre(async () => (await etatRegie()).patients.find((p) => p.patient === x.patient && p.unite === 'REA' && !p.enVeille), 'patient en réanimation');
      for (const y of [B, C, D]) if (y.patient === x.patient) Object.assign(y, { chambre: place.chambre, appareil: place.appareil });
      await attendre(async () => (await carte(inf, place).count()) === 1 && (await carte(inf, x).count()) === 0, 'carte dans la nouvelle chambre');
      montage.antenne(inf, 'L’écran peut n’afficher que la réanimation ; les alertes des deux services restent visibles');
      await cliquer(inf, '#filtres-service button[data-service="REA"]');
      const rea = Number(sql("SELECT count(*) FROM sejour WHERE unite='REA' AND sortie IS NULL"));
      await attendre(async () => (await inf.locator('.carte:visible').count()) === rea, `${rea} cartes de réanimation`);
      const services = await inf.locator('.carte:visible .carte-service').allTextContents();
      verifier(services.every((t) => t === 'Réa'), `services affichés : ${services}`);
      await pause(2500);
      await capture(inf, 'reanimation');
      await cliquer(inf, carte(inf, place));
      const parcours = await attendre(() => texte(inf, '#detail-identite .parcours'), 'parcours dans le dossier');
      verifier(parcours.includes(`USC ch. ${x.chambre}`) && parcours.includes(`Réanimation ch. ${place.chambre}`), parcours);
      await inf.locator('#detail-identite .parcours').scrollIntoViewIfNeeded();
      await pause(2000);
      await capture(inf, 'parcours-reanimation');
      await inf.keyboard.press('Escape');
      await cliquer(inf, '#filtres-service button[data-service=""]');
      const tous = Number(sql('SELECT count(*) FROM sejour WHERE sortie IS NULL'));
      await attendre(async () => (await inf.locator('.carte:visible').count()) === tous, 'toutes les cartes');
      montage.coupe();
      verifier(sql(`SELECT count(*) FROM sejour WHERE ipp='${x.patient}' AND unite='REA' AND sortie IS NULL`) === '1', 'séjour déplacé en base');
      return `chambre ${x.chambre} vers ${place.chambre}, ${rea} patients en réanimation sur ${tous}`;
    });

    await etape('15. Administrateur : comptes, appareils et journal d’audit, mais aucun patient', async () => {
      adm = await ecran(POSTE);
      await connecter(adm, 'admin', mdp['comptes.admin']);
      await attendre(async () => (await adm.locator('#audit tr').count()) > 3, 'journal d’audit');
      montage.antenne(adm, 'L’administrateur gère les comptes et les appareils, sans voir les patients');
      await pause(3000);
      montage.antenne(adm, 'Journal d’audit : qui s’est connecté, qui a acquitté, qui a exporté');
      await adm.locator('#t-audit').scrollIntoViewIfNeeded();
      await adm.locator('#t-audit').evaluate((e) => e.scrollIntoView({ block: 'start' }));
      await pause(4500);
      await capture(adm, 'administration');
      montage.coupe();
      const statut = await adm.evaluate(() => fetch('/api/sejours').then((r) => r.status));
      verifier(statut === 403, `/api/sejours : HTTP ${statut}`);
      const actions = sql('SELECT string_agg(DISTINCT action, \',\') FROM journal_audit');
      for (const a of ['CONNEXION', 'ACQUITTEMENT', 'ESCALADE', 'EXPORT_FHIR']) verifier(actions.includes(a), `${a} absent du journal`);
      return `patients : 403 ; journal : ${actions}`;
    });

    await etape('16. Le poste tombe et redémarre : la page se reconnecte, rien n’est perdu', async () => {
      const ouvertes = alertes(C, 'AND fin IS NULL');
      await releverSons();
      montage.antenne(inf, 'Panne du poste : on arrête le programme');
      await inf.evaluate(() => scrollTo({ top: 0 }));
      await arreter(poste);
      await attendre(async () => !(await texte(inf, '#connexion')).includes('Temps réel'), 'perte de connexion signalée', 15000);
      const pendant = await texte(inf, '#connexion');
      await pause(1500);
      await capture(inf, 'poste-arrete');
      montage.antenne(inf, 'Redémarrage : les écrans et les appareils se reconnectent seuls');
      poste = lancerJava('com.medmon.app.Application', [reglages], 'poste.log');
      // Les sessions sont en mémoire : après un redémarrage, le soignant se reconnecte.
      await attendre(async () => inf.url().includes('connexion') || (await texte(inf, '#connexion')).includes('Temps réel'), 'reconnexion', 40000);
      if (inf.url().includes('connexion')) await connecter(inf, 'infirmier', mdp['comptes.infirmier']);
      await attendre(async () => (await texte(inf, '#connexion')).includes('Temps réel'), 'temps réel');
      await attendre(async () => (await classes(inf, C)).includes('BASSE'), 'alerte retrouvée sur la carte', 20000);
      const acquittes = await inf.evaluate(() => fetch('/api/acquittements').then((r) => r.json()));
      verifier(acquittes.some((x) => x.par === 'infirmier'), 'acquittement oublié');
      await pause(3000);
      montage.coupe();
      verifier(alertes(C, 'AND fin IS NULL') >= Math.min(ouvertes, 1), 'alertes perdues');
      return `pendant la panne : « ${pendant.trim()} » ; alertes et acquittement retrouvés`;
    });

    await etape('17. Journal des alertes : cohérent avec la base', async () => {
      montage.antenne(inf, 'Le journal des alertes des dernières 24 heures');
      await cliquer(inf, '.menu a[data-vue="journal"]');
      await inf.locator('#vue-journal').waitFor();
      await attendre(async () => (await inf.locator('#journal-corps tr').count()) === Number(sql('SELECT count(*) FROM alerte')), 'autant de lignes qu’en base', 8000);
      await pause(3000);
      await capture(inf, 'journal');
      const n = await inf.locator('#journal-corps tr').count();
      montage.coupe();
      await inf.locator('.menu a[data-vue="ensemble"]').click();
      return `${n} alertes affichées = ${n} en base`;
    });

    await etape('18. Fausse alerte de l’étape 6 : toujours aucune alerte à la fin du scénario', async () => {
      const n = alertes(B, "AND type <> 'FREQUENCE_CARDIAQUE'");   // celle du seuil réglé à l'étape 11 bis est voulue
      verifier(n === 0, `${n} alerte(s) pour la chambre ${B.chambre}`);
      return '3 chutes de saturation, 0 alerte';
    });

    await etape('19. Affichage sur téléphone', async () => {
      await inf.setViewportSize({ width: 390, height: 844 });
      await pause(800);
      const depasse = await inf.evaluate(() => document.documentElement.scrollWidth - innerWidth);
      await inf.locator('.menu a[data-vue="ensemble"]').click();
      await pause(500);
      await capture(inf, 'telephone');
      verifier(depasse <= 0, `la page dépasse de ${depasse} px`);
      await inf.click('.menu a[data-vue="seuils-service"]');
      await pause(300);
      verifier(await inf.evaluate(() => document.documentElement.scrollWidth - innerWidth) <= 0, 'les seuils du service dépassent en largeur');
      await inf.click('.menu a[data-vue="ensemble"]');
      await cliquer(inf, '#compte-ouvrir');
      verifier(await inf.locator('.session-sortir').isVisible(), 'déconnexion introuvable sur téléphone');
      await cliquer(inf, '#compte-ouvrir');
      await cliquer(inf, carte(inf, B));
      await cliquer(inf, '#aller-seuils');
      await pause(500);
      verifier(await inf.locator('#seuils-liste .seuil').first().isVisible(), 'seuils introuvables sur téléphone');
      verifier(await inf.locator('#detail').evaluate((e) => e.scrollWidth - e.clientWidth) <= 0, 'le dossier dépasse en largeur');
      await capture(inf, 'telephone-seuils');
      await inf.keyboard.press('Escape');
      return '390 × 844, sans défilement horizontal, seuils et déconnexion accessibles';
    });

    await etape('20. Aucune erreur JavaScript pendant tout le parcours', async () => {
      // Les refus 401 et 403 demandés par le test et la panne du poste écrivent aussi dans la console.
      const vraies = erreursPage.filter((e) => !/Failed to load resource|ERR_CONNECTION_REFUSED|EventSource|ERR_INCOMPLETE/.test(e));
      verifier(!vraies.length, vraies.join(' | '));
      return `aucune (${erreursPage.length} erreurs réseau attendues)`;
    });
  } catch (e) {
    console.error('Parcours interrompu :', e);
    resultats.push({ nom: 'Parcours complet', ok: false, ms: 0, detail: e.message });
  }

  // ------------------------------------------------------------------ fin
  let video = '';
  if (montage.actif) {
    try {
      await releverSons();
      const joues = await montage.bandeSon(inf, [...sons.values()]);
      await montage.terminer(navigateur, path.join(SORTIE, 'parcours.mp4'));
      video = `Vidéo : parcours.mp4 (${Math.round(montage.duree)} s). Les attentes sont coupées au montage. L'enregistrement d'écran n'a pas de son : `
        + `les ${joues} alarmes entendues sont rejouées par le synthétiseur de l'application, aux instants où la page les a déclenchées.`;
    } catch (e) { video = `Vidéo non produite : ${e.message.split('\n')[0]}`; console.error(e); }
  } else video = 'Pas de vidéo : ffmpeg absent.';
  await nettoyer();

  const ok = resultats.filter((r) => r.ok).length;
  const lignes = resultats.map((r) => `| ${r.ok ? '✅' : '❌'} | ${r.nom} | ${(r.ms / 1000).toFixed(1)} s | ${r.detail.replace(/\|/g, '\\|')} |`);
  fs.writeFileSync(path.join(SORTIE, 'rapport.md'), `# Parcours de test de A à Z

${new Date().toLocaleString('fr-FR', { timeZone: 'Europe/Paris' })} · ${ok}/${resultats.length} étapes réussies · ${((Date.now() - debutParcours) / 1000).toFixed(0)} s

Réglages : \`deploiement/demo.properties\` (escalade raccourcie), épisodes spontanés coupés pour un résultat reproductible.

| | Étape | Durée | Détail |
| --- | --- | --- | --- |
${lignes.join('\n')}

${video}
`);
  console.log(`\n${ok}/${resultats.length} étapes réussies. Rapport : ${path.join(SORTIE, 'rapport.md')}`);
  process.exit(ok === resultats.length ? 0 : 1);
})().catch((e) => { console.error(e); process.exit(2); });
