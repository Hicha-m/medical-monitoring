/*
 * Mesure de fluidité et de coût : 1 Hz contre 4 Hz, avec peu et beaucoup d'appareils.
 *
 * Pour chaque scénario : base vidée, application + simulateur lancés, page ouverte dans Chromium.
 * Après 8 s de chauffe, on mesure pendant 20 s :
 *   - côté page : images dessinées par seconde, temps de dessin par image, part du temps
 *     où le fil principal du navigateur est occupé (métrique TaskDuration de Chrome) ;
 *   - côté serveur : CPU du processus Java (en % d'un cœur), mesures insérées par seconde.
 * Les scénarios à 6 appareils sont aussi filmés (vidéo de 15 s) pour juger à l'œil.
 *
 * Usage : node e2e/fluidite.js [dossierSortie]
 */
'use strict';

const { chromium } = require('playwright');
const { spawn, execFileSync } = require('child_process');
const fs = require('fs');
const path = require('path');

const RACINE = path.resolve(__dirname, '..');
const SORTIE = path.resolve(process.argv[2] || path.join(RACINE, 'target', 'fluidite'));
const CLASSPATH = `${RACINE}/target/medical-monitoring.jar:${RACINE}/target/lib/*`;
const URL = 'https://localhost:8443/';
const CHAUFFE_MS = 12000, MESURE_MS = 20000;
const SCENARIOS = [
  { nom: '6 appareils, 1 Hz', appareils: 6, periodeMs: 1000, video: true },
  { nom: '6 appareils, 4 Hz', appareils: 6, periodeMs: 250, video: true },
  { nom: '200 appareils, 1 Hz', appareils: 200, periodeMs: 1000 },
  { nom: '200 appareils, 4 Hz', appareils: 200, periodeMs: 250 },
  { nom: '1000 appareils, 1 Hz', appareils: 1000, periodeMs: 1000 },
  { nom: '1000 appareils, 4 Hz', appareils: 1000, periodeMs: 250 },
];

fs.mkdirSync(SORTIE, { recursive: true });
const pause = (ms) => new Promise((r) => setTimeout(r, ms));
const TICKS = Number(execFileSync('getconf', ['CLK_TCK']).toString().trim());

function sql(requete) {
  return execFileSync('psql', ['-h', 'localhost', '-U', 'medmon', '-d', 'medmon', '-tAc', requete],
      { env: { ...process.env, PGPASSWORD: 'medmon' } }).toString().trim();
}
function lancerJava(classe, args, journal) {
  const p = spawn('java', ['-cp', CLASSPATH, classe, ...args], { cwd: RACINE, stdio: ['ignore', 'pipe', 'pipe'] });
  const flux = fs.createWriteStream(path.join(SORTIE, journal), { flags: 'a' });
  p.stdout.pipe(flux); p.stderr.pipe(flux);
  return p;
}
function arreter(p) {
  return new Promise((r) => {
    if (!p || p.exitCode !== null) return r();
    p.once('exit', r); p.kill('SIGTERM');
    setTimeout(() => { if (p.exitCode === null) p.kill('SIGKILL'); }, 5000);
  });
}
/** Temps CPU (s) consommé par un processus : utime + stime de /proc/<pid>/stat. */
function cpu(pid) {
  const champs = fs.readFileSync(`/proc/${pid}/stat`, 'utf8').split(') ')[1].split(' ');
  return (Number(champs[11]) + Number(champs[12])) / TICKS;
}

async function scenario(navigateur, s) {
  try { sql('TRUNCATE mesure, alerte'); } catch { /* première exécution */ }
  const config = path.join(SORTIE, `simu-${s.appareils}-${s.periodeMs}.properties`);
  fs.writeFileSync(config, `simulateur.nombreAppareils=${s.appareils}\nsimulateur.periodeMs=${s.periodeMs}\nsimulateur.probabiliteAnomalie=0.03\n`);
  const app = lancerJava('com.medmon.app.Application', [], 'application.log');
  const contexte = await navigateur.newContext({
    viewport: { width: 1440, height: 900 }, deviceScaleFactor: s.video ? 2 : 1, ignoreHTTPSErrors: true,
    ...(s.video ? { recordVideo: { dir: SORTIE, size: { width: 1440, height: 900 } } } : {}),
  });
  const page = await contexte.newPage();
  const erreurs = [];
  page.on('pageerror', (e) => erreurs.push(e.message));
  for (let i = 0; i < 80; i++) {
    try { await page.goto(URL, { timeout: 2000 }); break; } catch { await pause(250); }
  }
  const simu = lancerJava('com.medmon.simulateur.Simulateur', [config], 'simulateur.log');
  const cdp = await contexte.newCDPSession(page);
  await cdp.send('Performance.enable');
  await pause(CHAUFFE_MS);

  const metrique = async () => Object.fromEntries((await cdp.send('Performance.getMetrics')).metrics.map((m) => [m.name, m.value]));
  const lire = () => page.evaluate(() => ({ images: 0, msDessin: 0, mesures: 0, ...window.medmonRendu }));
  const [m0, r0, c0, n0, t0] = [await metrique(), await lire(), cpu(app.pid), Number(sql('SELECT count(*) FROM mesure')), Date.now()];
  await pause(MESURE_MS);
  const [m1, r1, c1, n1, t1] = [await metrique(), await lire(), cpu(app.pid), Number(sql('SELECT count(*) FROM mesure')), Date.now()];
  const duree = (t1 - t0) / 1000;
  const images = r1.images - r0.images;
  const res = {
    scenario: s.nom,
    mesuresParSecondeRecues: Math.round((r1.mesures - r0.mesures) / duree),
    imagesParSeconde: Math.round(images / duree),
    msDessinParImage: +((r1.msDessin - r0.msDessin) / Math.max(1, images)).toFixed(2),
    filPrincipalOccupe: `${Math.round(((m1.TaskDuration - m0.TaskDuration) / duree) * 100)} %`,
    cpuServeur: `${Math.round(((c1 - c0) / duree) * 100)} %`,
    insertionsParSeconde: Math.round((n1 - n0) / duree),
    erreursJs: erreurs.length,
  };
  if (s.video) {
    await page.locator('.carte').first().screenshot({ path: path.join(SORTIE, `carte-${s.periodeMs}ms.png`) });
  }
  await arreter(simu);
  const video = page.video();
  await contexte.close();
  if (video) fs.renameSync(await video.path(), path.join(SORTIE, `fluidite-${s.periodeMs}ms.webm`));
  await arreter(app);
  return res;
}

(async () => {
  const navigateur = await chromium.launch();
  const resultats = [];
  for (const s of SCENARIOS) {
    process.stdout.write(`• ${s.nom} … `);
    const r = await scenario(navigateur, s);
    console.log(JSON.stringify(r));
    resultats.push(r);
  }
  await navigateur.close();
  fs.writeFileSync(path.join(SORTIE, 'resultats.json'), JSON.stringify(resultats, null, 2));
  const cols = Object.keys(resultats[0]);
  const md = [`| ${cols.join(' | ')} |`, `|${cols.map(() => '---').join('|')}|`,
    ...resultats.map((r) => `| ${cols.map((c) => r[c]).join(' | ')} |`)].join('\n');
  fs.writeFileSync(path.join(SORTIE, 'resultats.md'), md + '\n');
  console.log('\n' + md);
})().catch((e) => { console.error(e); process.exit(1); });
