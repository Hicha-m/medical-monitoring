// Joue les scénarios de la régie contre le vrai poste de surveillance et compare avec le résultat attendu.
// Pour chaque scénario : patient remis à la normale, scénario lancé par l'API de la régie, puis lecture des alertes
// du poste (/api/alertes/recentes) et des compteurs de rejet (/api/sante) sur la fenêtre du scénario.
//
//   NODE_TLS_REJECT_UNAUTHORIZED=0 node e2e/scenarios-regie.js <mdp infirmier> <mdp admin> [sortie.md]
//
// Prérequis : Application et Simulateur lancés (régie active), anomalies aléatoires coupées par le script.
// Les scénarios sont répartis en couloirs, un par patient, qui tournent en parallèle ; les scénarios qui lisent
// les compteurs globaux de /api/sante sont joués l'un après l'autre dans le même couloir.
'use strict';
const fs = require('fs');

const POSTE = process.env.POSTE || 'https://localhost:8443';
const REGIE = process.env.REGIE || 'https://localhost:8444';
const [mdpInfirmier, mdpAdmin, sortie = 'target/regie/essais.md'] = process.argv.slice(2);
if (!mdpInfirmier || !mdpAdmin) { console.error('usage : node e2e/scenarios-regie.js <mdp infirmier> <mdp admin> [sortie.md]'); process.exit(2); }

const COULOIRS = process.env.COULOIRS ? JSON.parse(process.env.COULOIRS) : {
  'PAT-001': ['degradation-lente'],
  'PAT-002': ['fin-de-vie', 'hemorragie'],
  'PAT-003': ['arret-cardiaque', 'reanimation', 'choc-septique'],
  'PAT-004': ['detresse-respiratoire', 'crise-hypertensive', 'tachycardie-brutale', 'bradycardie-bav', 'brassard-mal-pose'],
  'PAT-005': ['capteur-deplace', 'patient-qui-bouge', 'electrode-decollee', 'oscillation-seuil', 'artefacts-repetes',
              'capteur-debranche', 'coupure-reseau-courte', 'coupure-reseau-longue'],
  'PAT-006': ['capteur-defectueux', 'trame-corrompue', 'usurpation-patient', 'usurpation-appareil', 'inondation',
              'appareil-fige', 'derive-horloge'],
};
const COULOIR_COMPTEURS = 'PAT-006';
const FILTRE = process.env.SCENARIOS ? new Set(process.env.SCENARIOS.split(',')) : null;
const MARGE_MS = Number(process.env.MARGE_MS || 40_000);       // après la dernière étape : brassard (30 s) + confirmation
const REPOS_MS = Number(process.env.REPOS_MS || 25_000);       // après normalisation : les alertes se ferment
const COMPTEURS = ['lignesRejetees', 'usurpationsRefusees', 'mesuresInvraisemblables', 'mesuresLimitees',
  'incoherencesPatient', 'deconnexionsInactivite'];

const dormir = (ms) => new Promise((r) => setTimeout(r, ms));

async function connecter(base, identifiant, motdepasse, cookie) {
  const r = await fetch(base + '/api/connexion', {
    method: 'POST', redirect: 'manual',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body: new URLSearchParams({ identifiant, motdepasse }),
  });
  const c = (r.headers.getSetCookie() || []).find((x) => x.startsWith(cookie + '='));
  if (!c) throw new Error('connexion refusée sur ' + base);
  return c.split(';')[0];
}

let cPoste, cRegie;
const lire = async (base, cookie, chemin) => (await fetch(base + chemin, { headers: { Cookie: cookie } })).json();
async function regie(chemin, donnees) {
  const r = await fetch(REGIE + chemin, {
    method: 'POST', headers: { Cookie: cRegie, 'X-Medmon-Action': '1', 'Content-Type': 'application/x-www-form-urlencoded' },
    body: new URLSearchParams(donnees),
  });
  const j = await r.json();
  if (!r.ok) throw new Error(chemin + ' : ' + JSON.stringify(j));
  return j;
}

const hms = (ms) => (ms / 1000).toFixed(1) + ' s';

async function jouer(patient, s, chambre) {
  await regie('/api/executer', { script: 'normal', cibles: patient, nom: 'remise à zéro' });
  await dormir(REPOS_MS);
  const sante0 = await lire(POSTE, cPoste, '/api/sante');
  const debut = Date.now();
  await regie('/api/executer', { scenario: s.id, cibles: patient });
  await dormir(s.duree + MARGE_MS);
  const fin = Date.now();
  const sante1 = await lire(POSTE, cPoste, '/api/sante');
  const alertes = (await lire(POSTE, cPoste, '/api/alertes/recentes?heures=1'))
    .filter((a) => a.chambre === chambre && a.debut >= debut - 5000 && a.debut <= fin)   // SIGNAL_PERDU est daté de la dernière mesure reçue (jusqu'à 4 s avant pour la FR)
    .sort((a, b) => a.debut - b.debut);
  const deltas = {};
  // Compteurs globaux : attribués seulement au couloir qui joue les scénarios de rejet (les autres n'en produisent pas).
  if (patient === COULOIR_COMPTEURS) for (const k of COMPTEURS) if ((sante1[k] || 0) - (sante0[k] || 0)) deltas[k] = sante1[k] - sante0[k];
  const r = { patient, chambre, s, debut, fin, alertes, deltas };
  console.log(`${patient} ${s.id} : ${alertes.length} alerte(s) ${JSON.stringify(deltas)} ${alertes.map((a) => decrireAlerte(a, debut)).join(" ; ")}`);
  return r;
}

function decrireAlerte(a, debut) {
  const duree = a.fin ? ' fermée après ' + hms(a.fin - a.debut) : ' encore ouverte';
  return `${a.type === null ? 'SIGNAL' : a.type} ${a.niveau} ${a.gravite} à ${hms(a.debut - debut)} (valeur ${a.valeurDeclenchement})${duree}`;
}

(async () => {
  cPoste = await connecter(POSTE, 'infirmier', mdpInfirmier, '__Host-medmon_session');
  cRegie = await connecter(REGIE, 'admin', mdpAdmin, '__Host-medmon_regie');
  const catalogue = Object.fromEntries((await lire(REGIE, cRegie, '/api/scenarios')).map((s) => [s.id, s]));
  const etat = await lire(REGIE, cRegie, '/api/etat');
  const chambres = Object.fromEntries(etat.patients.map((p) => [p.patient, p.chambre]));
  await regie('/api/executer', { script: 'anomalies 0\nnormal', cibles: 'tous', nom: 'essais : patients stables' });

  const resultats = [];
  await Promise.all(Object.entries(COULOIRS).map(async ([patient, ids]) => {
    for (const id of ids) {
      if (FILTRE && !FILTRE.has(id)) continue;
      resultats.push(await jouer(patient, catalogue[id], chambres[patient]));
    }
  }));

  const ordre = Object.keys(catalogue);
  resultats.sort((a, b) => ordre.indexOf(a.s.id) - ordre.indexOf(b.s.id));
  const lignes = ['# Essais des scénarios de la régie', '',
    `Joué le ${new Date().toLocaleString('fr-FR')} contre le poste de surveillance (réglages par défaut de config.properties),`,
    'anomalies aléatoires coupées. Instants comptés depuis le lancement du scénario.', '',
    '| Scénario | Attendu | Observé (alertes du poste, compteurs /api/sante) |', '| --- | --- | --- |'];
  for (const r of resultats) {
    const obs = r.alertes.length ? r.alertes.map((a) => decrireAlerte(a, r.debut)).join('<br>') : '**aucune alerte**';
    const cpt = Object.keys(r.deltas).length ? '<br>' + Object.entries(r.deltas).map(([k, v]) => `${k} +${v}`).join(', ') : '';
    lignes.push(`| ${r.s.titre} (${r.patient}) | ${r.s.attendu} | ${obs}${cpt} |`);
  }
  fs.mkdirSync(require('path').dirname(sortie), { recursive: true });
  fs.writeFileSync(sortie, lignes.join('\n') + '\n');
  fs.writeFileSync(sortie.replace(/\.md$/, '.json'), JSON.stringify(resultats, null, 1));
  console.log('rapport : ' + sortie);
})().catch((e) => { console.error(e); process.exit(1); });
