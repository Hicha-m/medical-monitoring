// Partagé par observateur.js et intrus.js : client HTTPS du poste, connexion, horaire des attaques.
'use strict';
const fs = require('fs');
const https = require('https');

const HOTE = process.env.POSTE || 'poste';
const ca = fs.readFileSync('/certs/autorite.crt');
const PERIODE = Number(process.env.ATTAQUE_PERIODE_S) * 1000;
const DUREE = Number(process.env.ATTAQUE_DUREE_S) * 1000;
/** Les attaques occupent la fin de chaque période (heures rondes de l'horloge) : calme et attaque se comparent. */
const enAttaque = (t = Date.now()) => t % PERIODE >= PERIODE - DUREE;
/** Une valeur que seul l'intrus envoie : elle ne doit jamais apparaître à l'écran ni en base. */
const VALEUR_INTRUS = 213.37;

const agent = new https.Agent({ keepAlive: true, maxSockets: 6 });
/** Une requête ; rend { statut, corps, entetes, ms }. */
function requete(chemin, { methode = 'GET', cookie, formulaire, entetes = {}, delai = 15000 } = {}) {
  return new Promise((ok, ko) => {
    const debut = performance.now();
    const corps = formulaire === undefined ? null : new URLSearchParams(formulaire).toString();
    const req = https.request({ host: HOTE, port: 8443, path: chemin, method: methode, ca, agent, timeout: delai,
      headers: { ...(cookie && { Cookie: cookie }),
        ...(corps !== null && { 'Content-Type': 'application/x-www-form-urlencoded', 'Content-Length': Buffer.byteLength(corps) }), ...entetes } }, (rep) => {
      const morceaux = [];
      rep.on('data', (m) => morceaux.push(m));
      rep.on('end', () => ok({ statut: rep.statusCode, entetes: rep.headers, corps: Buffer.concat(morceaux).toString(), ms: performance.now() - debut }));
      rep.on('error', ko);
    });
    req.on('timeout', () => req.destroy(new Error('délai dépassé')));
    req.on('error', ko);
    req.end(corps ?? undefined);
  });
}
/** Ouvre une session ; rend le cookie, ou null si le poste refuse. */
async function connecter(identifiant, motdepasse) {
  const r = await requete('/api/connexion', { methode: 'POST', formulaire: { identifiant, motdepasse } });
  const cookie = r.entetes['set-cookie']?.[0].split(';')[0];
  return r.entetes.location === '/' && cookie ? cookie : null;
}
const ajouter = (fichier, objet) => fs.appendFileSync(`/resultats/${fichier}`, JSON.stringify(objet) + '\n');
const dormir = (ms) => new Promise((r) => setTimeout(r, ms));

module.exports = { HOTE, ca, enAttaque, VALEUR_INTRUS, requete, connecter, ajouter, dormir };
