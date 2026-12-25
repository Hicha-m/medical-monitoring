/*
 * Résume un profil CPU Chrome (.cpuprofile écrit par profilage-chargement.js avec PROFIL_CPU=1) :
 * temps propre par fonction et par ligne des modules du tableau de bord (app.js, tableau/), et temps total (inclusif).
 * Usage : node e2e/analyser-profil-cpu.js fichier.cpuprofile [nombre=20]
 */
'use strict';
const fs = require('fs');
const [fichier, n = 20] = process.argv.slice(2);
const p = JSON.parse(fs.readFileSync(fichier, 'utf8'));
const noeuds = new Map(p.nodes.map((x) => [x.id, x]));
const parent = new Map();
for (const x of p.nodes) for (const c of x.children || []) parent.set(c, x.id);
const temps = new Map();
p.samples.forEach((s, i) => temps.set(s, (temps.get(s) || 0) + (p.timeDeltas[i] || 0)));
const nom = (x) => `${x.callFrame.functionName || '(anonyme)'} ${x.callFrame.url.split('/').pop()}:${x.callFrame.lineNumber + 1}`;
const propre = new Map(), inclusif = new Map(), lignes = new Map();
/** Nos modules : app.js et tableau/*.js. */
const estNous = (url) => /\/(app|tableau\/[a-z]+)\.js$/.test(url);
let total = 0, actif = 0;
for (const [id, t] of temps) {
  const x = noeuds.get(id);
  total += t;
  if (!['(idle)', '(program)'].includes(x.callFrame.functionName)) actif += t;
  propre.set(nom(x), (propre.get(nom(x)) || 0) + t);
  const tick = (x.positionTicks || []).reduce((a, b) => a + b.ticks, 0);
  for (const pt of x.positionTicks || []) {
    if (!estNous(x.callFrame.url)) continue;
    const k = `${x.callFrame.url.split('/').pop()}:${pt.line}`;
    lignes.set(k, (lignes.get(k) || 0) + t * pt.ticks / tick);
  }
  const vus = new Set();
  for (let y = id; y != null; y = parent.get(y)) {
    const k = nom(noeuds.get(y));
    if (vus.has(k) || !estNous(noeuds.get(y).callFrame.url)) continue;
    vus.add(k);
    inclusif.set(k, (inclusif.get(k) || 0) + t);
  }
}
const ms = (us) => `${(us / 1000).toFixed(0).padStart(6)} ms`;
const top = (m) => [...m].sort((a, b) => b[1] - a[1]).slice(0, Number(n));
console.log(`Durée profilée ${ms(total)} · fil principal occupé ${ms(actif)} (hors idle/program)\n`);
console.log('Temps propre (fonction elle-même) :');
for (const [k, t] of top(propre)) console.log(`${ms(t)}  ${k}`);
console.log('\nTemps total des fonctions du tableau de bord (appels compris) :');
for (const [k, t] of top(inclusif)) console.log(`${ms(t)}  ${k}`);
console.log('\nLignes du tableau de bord les plus coûteuses :');
for (const [k, t] of top(lignes).slice(0, 10)) console.log(`${ms(t)}  ${k}`);
