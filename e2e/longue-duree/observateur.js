// L'écran de surveillance de l'essai : garde le flux temps réel ouvert, mesure la latence appareil → écran de chaque
// mesure, et interroge le poste comme la page. Une ligne JSON par minute dans releves.jsonl, les incidents à part.
'use strict';
const https = require('https');
const { HOTE, ca, enAttaque, VALEUR_INTRUS, requete, connecter, ajouter, dormir } = require('./commun');

let cookie = null;
let connexionLe = 0;
let minute;
const nouvelleMinute = () => { minute = { latences: new Map(), mesures: 0, alertes: 0, intrusions: 0, coupures: 0, erreurs: 0, api: {}, sante: [] }; };
nouvelleMinute();
const incident = (quoi, detail) => { minute.erreurs++; ajouter('incidents.jsonl', { t: Date.now(), quoi, detail: String(detail) }); };

async function session() {
  // Une session dure 12 h. Pas de reconnexion pendant une attaque : l'intrus bloque exprès le compte.
  if (cookie && (Date.now() - connexionLe < 10.5 * 3600e3 || (enAttaque() && Date.now() - connexionLe < 11.8 * 3600e3))) return cookie;
  const c = await connecter('infirmier', process.env.MOTDEPASSE);
  if (!c) throw new Error('connexion refusée');
  cookie = c; connexionLe = Date.now();
  return cookie;
}

const HORODATAGE = /"horodatage":(\d+)/;
const INTRUS = `"valeur":${VALEUR_INTRUS}`;
function lireFlux(c) {
  return new Promise((fin) => {
    const req = https.get({ host: HOTE, port: 8443, path: '/events', ca, agent: false, headers: { Cookie: c, Accept: 'text/event-stream' } }, (rep) => {
      if (rep.statusCode !== 200) { rep.resume(); return fin(`statut ${rep.statusCode}`); }
      let reste = '';
      rep.setEncoding('utf8');
      rep.on('data', (texte) => {
        const recu = Date.now();
        const lignes = (reste + texte).split('\n');
        reste = lignes.pop();
        for (const l of lignes) {
          if (l === 'event: alerte') minute.alertes++;
          if (!l.startsWith('data: {"appareilId"')) continue;
          if (l.includes(INTRUS)) { minute.intrusions++; incident('mesure de l’intrus à l’écran', l); }
          const ms = Math.max(0, recu - Number(HORODATAGE.exec(l)[1]));
          minute.latences.set(ms, (minute.latences.get(ms) || 0) + 1);
          minute.mesures++;
        }
      });
      rep.on('end', () => fin('fin du flux')); rep.on('error', (e) => fin(e.message));
    });
    req.setTimeout(30000, () => req.destroy(new Error('flux muet depuis 30 s')));   // le poste envoie un ping toutes les 15 s
    req.on('error', (e) => fin(e.message));
  });
}
(async () => {
  for (;;) {
    try { const raison = await lireFlux(await session()); minute.coupures++; incident('flux interrompu', raison); }
    catch (e) { incident('connexion', e.message); }
    await dormir(2000);
  }
})();

// Le tas Java monte et descend avec le ramasse-miettes : son minimum sur la minute dit ce qui reste vraiment occupé.
setInterval(async () => {
  try { minute.sante.push(JSON.parse((await requete('/api/sante')).corps)); } catch (e) { incident('/api/sante', e.message); }
}, 5000);

/** Ce que fait un écran qu'on ouvre ou qu'on recharge. */
async function commeUnePage() {
  if (!cookie) return null;
  for (const chemin of ['/api/sejours', '/api/recentes', '/api/alertes/actives', '/api/alertes/recentes']) {
    try {
      const r = await requete(chemin, { cookie });
      if (r.statut !== 200) incident(chemin, `statut ${r.statut}`);
      minute.api[chemin] = [Math.round(r.ms), r.corps.length];
      if (chemin === '/api/alertes/actives' && r.statut === 200) {
        const actives = JSON.parse(r.corps);
        minute.alertesActives = actives.length;
        const a = actives.at(-1);   // une prise en compte par minute : l'écriture d'un soignant pendant la charge
        if (a) {
          const p = await requete('/api/alertes/acquitter', { methode: 'POST', cookie, formulaire: { id: a.id }, entetes: { 'X-Medmon-Action': '1' } });
          if (p.statut !== 200 && p.statut !== 409) incident('acquittement', `statut ${p.statut}`);
          minute.api.acquitter = [Math.round(p.ms), p.corps.length];
        }
      }
    } catch (e) { incident(chemin, e.message); }
  }
}
function centiles(histogramme) {
  const valeurs = [...histogramme].sort((a, b) => a[0] - b[0]);
  const total = valeurs.reduce((n, v) => n + v[1], 0);
  const c = (p) => { let cumul = 0; for (const [ms, n] of valeurs) { cumul += n; if (cumul >= p * total) return ms; } return null; };
  return { p50: c(0.5), p95: c(0.95), p99: c(0.99), p999: c(0.999), max: valeurs.at(-1)?.[0] ?? null };
}
(async () => {
  for (;;) {
    await dormir(60000 - (Date.now() % 60000));   // minutes rondes : une minute est entièrement calme ou entièrement en attaque
    const m = minute; const t = Date.now() - 30000;
    nouvelleMinute();
    const memoire = m.sante.map((x) => x.memoireUtiliseeMo);
    ajouter('releves.jsonl', { t, attaque: enAttaque(t), mesuresEcran: m.mesures, alertesEcran: m.alertes, alertesActives: m.alertesActives,
      intrusions: m.intrusions, coupures: m.coupures, erreurs: m.erreurs, latence: centiles(m.latences), histogramme: [...m.latences],
      memoireMin: memoire.length ? Math.min(...memoire) : null, memoireMax: memoire.length ? Math.max(...memoire) : null,
      cpuMoyen: m.sante.reduce((s, x) => s + x.chargeCpuProcessus, 0) / (m.sante.length || 1),
      attenteMax: Math.max(0, ...m.sante.map((x) => x.mesuresEnAttenteEcriture)), api: m.api, sante: m.sante.at(-1) ?? null });
    commeUnePage();
  }
})();
