// Bilan d'un essai de longue durée : node e2e/longue-duree/analyser.js <dossier des résultats>
// Écrit bilan.md, et heures.csv (une ligne par heure). Première tranche de 15 min exclue : la JVM chauffe et tout se connecte.
'use strict';
const fs = require('fs');
const path = require('path');

const dossier = path.resolve(process.argv[2] || 'target/longue-duree');
const CHAUFFE = Number(process.env.CHAUFFE_MIN || 15) * 60e3;
const lire = (f) => { try { return fs.readFileSync(path.join(dossier, f), 'utf8'); } catch { return ''; } };
const jsonl = (f) => lire(f).split('\n').filter(Boolean).map((l) => JSON.parse(l));
const debut = Number(lire('debut')) * 1000;
const tous = jsonl('releves.jsonl').filter((r) => r.sante);
const r = tous.filter((x) => x.t - 30000 >= debut + CHAUFFE);
if (r.length < 2) { console.error('pas assez de relevés'); process.exit(1); }

const mo = (o) => Math.round(o / 1048576);
const n = (x, d = 0) => (x === null || x === undefined || Number.isNaN(x) ? '—' : x.toLocaleString('fr-FR', { minimumFractionDigits: d, maximumFractionDigits: d }));
const somme = (l, f) => l.reduce((s, x) => s + f(x), 0);
function centiles(lignes) {
  const h = new Map();
  for (const x of lignes) for (const [ms, c] of x.histogramme) h.set(ms, (h.get(ms) || 0) + c);
  const v = [...h].sort((a, b) => a[0] - b[0]); const total = somme(v, (x) => x[1]);
  const c = (p) => { let k = 0; for (const [ms, q] of v) { k += q; if (k >= p * total) return ms; } return null; };
  return { total, p50: c(0.5), p95: c(0.95), p99: c(0.99), p999: c(0.999), max: v.at(-1)?.[0] ?? null, tardives: somme(v.filter((x) => x[0] > 1000), (x) => x[1]) };
}
/** Pente par heure (moindres carrés) : une fuite se voit comme une montée régulière. */
function pente(points) {
  const mx = somme(points, (p) => p[0]) / points.length; const my = somme(points, (p) => p[1]) / points.length;
  return somme(points, (p) => (p[0] - mx) * (p[1] - my)) / (somme(points, (p) => (p[0] - mx) ** 2) || 1);
}

const a = (tous[tous.indexOf(r[0]) - 1] ?? r[0]).sante; const b = r.at(-1).sante; const delta = (c) => b[c] - a[c];
const duree = (r.at(-1).t - r[0].t + 60e3) / 3600e3;
const redemarrage = tous.some((x, i) => i && x.sante.depuisSecondes < tous[i - 1].sante.depuisSecondes);
const lat = centiles(r); const calme = centiles(r.filter((x) => !x.attaque)); const attaque = centiles(r.filter((x) => x.attaque));

const heures = new Map();
for (const x of r) { const h = Math.floor((x.t - debut) / 3600e3); if (!heures.has(h)) heures.set(h, []); heures.get(h).push(x); }
const parHeure = [...heures].map(([h, l]) => {
  const c = centiles(l); const f = l.at(-1).sante;
  return { h, patients: Math.min(...l.map((x) => x.sante.sejoursEnCours)), mesures: c.total, p50: c.p50, p99: c.p99, max: c.max,
    memoire: Math.min(...l.map((x) => x.memoireMin)), cpu: 100 * somme(l, (x) => x.cpuMoyen) / l.length, attente: Math.max(...l.map((x) => x.attenteMax)),
    detail: mo(f.octetsMesuresBrutes), minutes: mo(f.octetsResumesMinute), disque: mo(f.octetsSurDisque), conservation: f.dureeDernierTourConservationMs, alertes: Math.max(...l.map((x) => x.alertesActives ?? 0)), coupures: somme(l, (x) => x.coupures) };
});
fs.writeFileSync(path.join(dossier, 'heures.csv'), 'heure,patients_min,mesures_ecran,p50_ms,p99_ms,max_ms,memoire_plancher_mo,cpu_pct,attente_ecriture_max,detail_mo,resumes_minute_mo,mesures_sur_disque_mo,conservation_ms,alertes_en_cours_max,coupures_ecran\n'
  + parHeure.map((x) => [x.h, x.patients, x.mesures, x.p50, x.p99, x.max, x.memoire, x.cpu.toFixed(1), x.attente, x.detail, x.minutes, x.disque, x.conservation, x.alertes, x.coupures].join(',')).join('\n') + '\n');

const conteneurs = {};
for (const l of lire('conteneurs.csv').split('\n').filter(Boolean)) {
  const [t, nom, cpu, mem] = l.split(';'); const m = /([\d.]+)(KiB|MiB|GiB)/.exec(mem);
  if (!m || t * 1000 < debut + CHAUFFE) continue;
  (conteneurs[nom.replace(/^medmon-essai-|-\d+$/g, '')] ??= []).push([(t * 1000 - debut) / 3600e3, m[1] * { KiB: 1 / 1024, MiB: 1, GiB: 1024 }[m[2]], parseFloat(cpu)]);
}
const base = lire('base.csv').split('\n').filter(Boolean).map((l) => l.split('|'));
const instants = [...new Set(base.map((x) => x[0]))];
const tables = base.filter((x) => x[0] === instants.at(-1)).sort((x, y) => y[3] - x[3]);
const tailleDebut = base.length ? mo(base[0][1]) : null; const tailleFin = base.length ? mo(base.at(-1)[1]) : null;

const essais = {};
for (const l of jsonl('intrus.jsonl')) for (const [k, v] of Object.entries(l.essais)) { const e = essais[k] ??= { refuse: 0, accepte: 0, erreur: 0 }; for (const c in v) e[c] += v[c]; }
const compter = (f, cle) => Object.entries(jsonl(f).reduce((o, x) => { o[x[cle]] = (o[x[cle]] || 0) + 1; return o; }, {})).map(([k, v]) => `${k} (${v})`).join(', ') || 'aucun';

const L = [];
L.push(`## Bilan : ${n(duree, 1)} h mesurées, ${n(Math.min(...r.map((x) => x.sante.sejoursEnCours)))} à ${n(Math.max(...r.map((x) => x.sante.sejoursEnCours)))} patients présents`, '');
L.push('| Mesure | Résultat |', '| --- | ---: |');
L.push(`| Mesures reçues par le poste | ${n(delta('mesuresRecues'))} (${n(delta('mesuresRecues') / duree / 3600)}/s) |`);
// Le compteur « écrites » n'avance qu'à la fin d'un lot (500 mesures au plus) : l'écart varie sans arrêt. Une vraie perte
// ne se rattraperait pas : le plus petit écart relevé dans la dernière partie de l'essai la majore.
const ecart = (x) => x.sante.mesuresRecues - x.sante.mesuresEcrites - x.sante.mesuresEnAttenteEcriture - x.sante.doublonsIgnores;
L.push(`| Reçues et pas encore comptées écrites (lot en cours) : plus petit / plus grand écart, dernier quart | ${n(Math.min(...r.slice(-Math.ceil(r.length / 4)).map(ecart)))} / ${n(Math.max(...r.slice(-Math.ceil(r.length / 4)).map(ecart)))} |`);
L.push(`| Abandonnées / échecs d'écriture | ${n(b.mesuresAbandonnees)} / ${n(b.echecsEcriture)} |`);
L.push(`| Affichées à l'écran d'essai | ${n(lat.total)} |`);
L.push(`| Latence appareil → écran p50 / p95 / p99 / p99,9 / max | ${n(lat.p50)} / ${n(lat.p95)} / ${n(lat.p99)} / ${n(lat.p999)} / ${n(lat.max)} ms |`);
L.push(`| Mesures affichées avec plus d'une seconde de retard | ${n(lat.tardives)} |`);
L.push(`| Coupures de l'écran | ${n(somme(r, (x) => x.coupures))} |`);
L.push(`| Poste redémarré pendant l'essai | ${redemarrage ? 'OUI' : 'non'} |`);
L.push(`| Plancher de mémoire Java, première / dernière heure | ${n(parHeure[0].memoire)} / ${n(parHeure.at(-1).memoire)} Mo |`);
L.push(`| Pente du plancher de mémoire | ${n(pente(parHeure.map((x) => [x.h, x.memoire])), 2)} Mo/h |`);
L.push(`| Plus longue file d'écriture | ${n(Math.max(...r.map((x) => x.attenteMax)))} mesures |`);
L.push(`| Base entière, début / fin | ${n(tailleDebut)} / ${n(tailleFin)} Mo |`);
L.push(`| Incidents notés par l'écran d'essai | ${compter('incidents.jsonl', 'quoi')} |`);
if (lire('arret.txt')) L.push(`| Arrêt anticipé | ${lire('arret.txt').trim()} |`);
L.push('', '### Conteneurs', '| Conteneur | CPU moyen (100 % = 1 cœur) | Mémoire début / fin / max | Pente |', '| --- | ---: | ---: | ---: |');
for (const [k, v] of Object.entries(conteneurs)) L.push(`| ${k} | ${n(somme(v, (x) => x[2]) / v.length, 1)} % | ${n(v[0][1])} / ${n(v.at(-1)[1])} / ${n(Math.max(...v.map((x) => x[1])))} Mo | ${n(pente(v), 2)} Mo/h |`);
L.push('', '### Plus grosses tables à la fin', '| Table | Taille | Lignes (estimation) |', '| --- | ---: | ---: |');
for (const x of tables.slice(0, 8)) L.push(`| ${x[2]} | ${n(mo(x[3]))} Mo | ${n(Number(x[4]))} |`);
L.push('', '### Refus de sécurité pendant la charge (MET-12)', '| Tentative | Essais | Refusés | Acceptés | Sans réponse claire |', '| --- | ---: | ---: | ---: | ---: |');
for (const [k, v] of Object.entries(essais)) L.push(`| ${k} | ${n(v.refuse + v.accepte + v.erreur)} | ${n(v.refuse)} | ${n(v.accepte)} | ${n(v.erreur)} |`);
L.push('', `Mesures de l'intrus vues à l'écran : ${n(somme(tous, (x) => x.intrusions))}. En base : ${lire('bilan-base.txt').trim().replace(/\n/g, ' ; ') || 'non relevé'} (alertes : toutes, puis celles levées par l'intrus ; séjours : tous).`, '');
L.push('| Surveillance | p50 | p95 | p99 | p99,9 | Max | CPU du poste |', '| --- | ---: | ---: | ---: | ---: | ---: | ---: |');
for (const [k, c, f] of [['minutes calmes', calme, false], ['minutes d’attaque', attaque, true]]) {
  const l = r.filter((x) => x.attaque === f);
  L.push(`| ${k} (${l.length}) | ${n(c.p50)} | ${n(c.p95)} | ${n(c.p99)} | ${n(c.p999)} | ${n(c.max)} ms | ${n(100 * somme(l, (x) => x.cpuMoyen) / (l.length || 1), 1)} % |`);
}
fs.writeFileSync(path.join(dossier, 'bilan.md'), L.join('\n') + '\n');
console.log(L.join('\n'));
