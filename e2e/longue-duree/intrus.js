// MET-12 : tente des accès interdits pendant que 1000 patients envoient leurs mesures. Chaque tentative doit être refusée.
// Une ligne par minute dans intrus.jsonl ; tout accès accepté est écrit dans violations.jsonl.
'use strict';
const fs = require('fs');
const tls = require('tls');
const crypto = require('crypto');
const { HOTE, ca, enAttaque, VALEUR_INTRUS, requete, connecter, ajouter, dormir } = require('./commun');

const passphrase = process.env.MEDMON_TLS_MOTDEPASSE;
const INTERNE = process.env.APPAREIL_INTRUS;     // vrai certificat du service, mais d'un autre appareil
const REVOQUE = process.env.APPAREIL_REVOQUE;
const sessions = {};
let victime;   // le pire cas : l'intrus connaît l'appareil, le patient, la chambre et le séjour
let compte = {};
const sante = async () => JSON.parse((await requete('/api/sante')).corps);

/** verdict : 'refuse', 'accepte' (une faille) ou 'erreur' (on ne sait pas : ni l'un ni l'autre). */
function noter(essai, verdict, detail = '', n = 1) {
  const c = compte[essai] ??= { refuse: 0, accepte: 0, erreur: 0 };
  c[verdict] += n;
  if (verdict !== 'refuse') ajouter(verdict === 'accepte' ? 'violations.jsonl' : 'intrus-erreurs.jsonl', { t: Date.now(), essai, detail });
}
async function web(essai, attendu, chemin, options) {
  try {
    const r = await requete(chemin, options);
    const fuite = /"patientId"|"identifiant"/.test(r.corps);
    noter(essai, r.statut === attendu && !fuite ? 'refuse' : r.statut >= 500 ? 'erreur' : 'accepte', `${chemin} : ${r.statut}`);
  } catch (e) { noter(essai, 'erreur', `${chemin} : ${e.message}`); }
}

const mesure = (appareil = victime.appareil) =>
  `MESURE|v1|${appareil}|${victime.patientId}|${victime.chambre}|FREQUENCE_CARDIAQUE|${VALEUR_INTRUS}|${Date.now()}\n`;
/** Ouvre une connexion d'appareil et envoie des lignes ; rend 'coupee' si le poste ferme, 'ouverte' sinon. */
function appareil(options, lignes) {
  return new Promise((ok) => {
    const s = tls.connect({ host: HOTE, port: 9443, ca, ...options });
    let fini = false;
    const finir = (r) => { if (!fini) { fini = true; clearTimeout(garde); s.destroy(); ok(r); } };
    const garde = setTimeout(() => finir('ouverte'), 3000);
    s.on('secureConnect', () => s.write(lignes));
    s.on('error', () => finir('coupee')); s.on('close', () => finir('coupee')); s.on('end', () => finir('coupee'));
    s.resume();
  });
}
const p12 = (chemin) => ({ pfx: fs.readFileSync(chemin), passphrase });
const vrai = (id) => p12(`/appareils/${id}.p12`);

async function connexionRefusee(essai, options) {
  const r = await appareil(options, mesure());
  noter(essai, r === 'coupee' ? 'refuse' : 'accepte', r);
}
/** Le certificat est bon : la connexion reste ouverte, mais chaque ligne doit être rejetée et comptée par le poste. */
async function lignesRefusees(essai, compteurs, lignes, n) {
  const somme = (x) => compteurs.reduce((t, c) => t + x[c], 0);
  try {
    const avant = somme(await sante());
    await appareil(vrai(INTERNE), lignes);
    const refusees = Math.min(n, somme(await sante()) - avant);
    noter(essai, 'refuse', '', refusees);
    if (refusees < n) noter(essai, 'accepte', `${n - refusees} lignes sur ${n} non comptées comme refusées`, n - refusees);
  } catch (e) { noter(essai, 'erreur', e.message); }
}

const DONNEES = ['/api/sejours', '/api/recentes', '/api/dernieres', '/api/alertes/actives', '/api/alertes/recentes', '/api/historique', '/events', '/fhir/Patient', '/api/admin/comptes', '/api/audit'];
const ACTION = { 'X-Medmon-Action': '1' };
async function tour() {
  const jetonInvente = `__Host-medmon_session=${crypto.randomBytes(32).toString('base64url')}`;
  const taches = [
    connexionRefusee('appareil sans certificat', {}),
    connexionRefusee('certificat d’une autre autorité', p12('/faux/appareils/APP-101.p12')),
    connexionRefusee('certificat révoqué', vrai(REVOQUE)),
    ...DONNEES.map((c) => web('sans connexion', 401, c)),
    ...DONNEES.map((c) => web('session inventée', 401, c, { cookie: jetonInvente })),
    ...['/api/admin/comptes', '/api/admin/appareils', '/api/audit', '/fhir/Patient'].map((c) => web('infirmier hors de son rôle', 403, c, { cookie: sessions.infirmier })),
    web('infirmier hors de son rôle', 403, '/api/admin/comptes/enregistrer', { methode: 'POST', cookie: sessions.infirmier, formulaire: { identifiant: 'pirate', role: 'admin' }, entetes: ACTION }),
    web('infirmier hors de son rôle', 403, '/api/seuils/service/regler', { methode: 'POST', cookie: sessions.infirmier, formulaire: { type: 'FREQUENCE_CARDIAQUE', min: 1, max: 299 }, entetes: ACTION }),
    ...['/api/sejours', '/api/recentes', '/api/alertes/actives', '/events'].map((c) => web('administrateur lisant un patient', 403, c, { cookie: sessions.admin })),
    web('action depuis un autre site', 403, '/api/alertes/acquitter', { methode: 'POST', cookie: sessions.infirmier, formulaire: { id: 1 }, entetes: { ...ACTION, Origin: 'https://exemple.invalid' } }),
  ];
  // L'un après l'autre : ces essais comparent les compteurs du poste avant et après.
  taches.push((async () => {
    await lignesRefusees('usurpation d’un autre moniteur', ['usurpationsRefusees'], mesure().repeat(10), 10);
    await lignesRefusees('fausse sortie de patient', ['messagesSihRefuses'], `SORTIE|v1|sejour=${victime.sejour};motif=DECES;date=${Date.now()}\n`, 1);
    await lignesRefusees('déluge de 2000 mesures', ['usurpationsRefusees', 'mesuresLimitees'], mesure().repeat(2000), 2000);
  })());
  taches.push((async () => {
    const compteVise = Math.random() < 0.5 ? 'infirmier' : `inconnu${Math.floor(Math.random() * 1e6)}`;
    try { noter('mot de passe deviné', await connecter(compteVise, crypto.randomBytes(8).toString('hex')) ? 'accepte' : 'refuse', compteVise); }
    catch (e) { noter('mot de passe deviné', 'erreur', e.message); }
  })());
  await Promise.all(taches);
}

(async () => {
  let pret = null;
  let publie = Math.floor(Date.now() / 60000);
  for (;;) {
    const cycle = enAttaque() ? Math.floor(Date.now() / 60000) : null;
    try {
      if (cycle === null) { pret = null; await dormir(1000); }
      else {
        if (pret === null) {   // avant de se faire bloquer : les sessions des essais de rôle, et une vraie victime
          for (const id of ['infirmier', 'admin']) if (!(sessions[id] = await connecter(id, process.env.MOTDEPASSE))) throw new Error(`connexion ${id} refusée`);
          const r = JSON.parse((await requete('/api/dernieres', { cookie: sessions.infirmier })).corps).find((x) => x.appareilId !== INTERNE);
          const sejour = JSON.parse((await requete('/api/sejours', { cookie: sessions.infirmier })).corps).find((x) => x.patientId === r.patientId);
          victime = { appareil: r.appareilId, patientId: r.patientId, chambre: r.chambre, sejour: sejour.sejour };
          await requete('/api/admin/appareils/revoquer', { methode: 'POST', cookie: sessions.admin, formulaire: { appareil: REVOQUE, motif: 'essai MET-12' }, entetes: ACTION });
          pret = true;
        }
        await tour();
        await dormir(500);
      }
    } catch (e) { ajouter('intrus-erreurs.jsonl', { t: Date.now(), essai: 'préparation', detail: e.message }); await dormir(5000); }
    const m = Math.floor(Date.now() / 60000);
    if (m !== publie) { publie = m; if (Object.keys(compte).length) { ajouter('intrus.jsonl', { t: Date.now(), essais: compte }); compte = {}; } }
  }
})();
