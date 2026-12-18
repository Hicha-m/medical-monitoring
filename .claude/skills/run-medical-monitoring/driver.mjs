#!/usr/bin/env node
/*
 * Pilote du poste de surveillance medical-monitoring, pour un agent sans écran.
 *
 *   node .claude/skills/run-medical-monitoring/driver.mjs <commande> [args]
 *
 *   up [nbAppareils]         compile si besoin, lance l'application + le simulateur en arrière-plan
 *   down                     arrête ce que `up` a lancé
 *   status                   processus vivants + /api/sante (si la branche l'a)
 *   reset                    vide les tables mesure et alerte (à faire après un changement de branche)
 *   inject <ch> <bpm> [s]    appareil de test TLS (APP-<ch>/PAT-<ch>) : envoie <bpm> chaque seconde pendant s (déf. 15)
 *   raw "<ligne>"            envoie une ligne brute du protocole (tester le rejet d'une ligne invalide)
 *   alerts                   GET /api/alertes/actives
 *   ss <png> [vue]           capture du tableau de bord. vue : ensemble (déf.) | journal | detail:<ch> | mobile
 *   sql "<requête>"          requête psql sur la base medmon
 *
 * Journaux et PID : target/run/ (app.log, sim.log). Captures : chemin donné à `ss`.
 * Chemins relatifs à la racine du dépôt (le script s'y place tout seul).
 */
import { spawn, execFileSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import tls from 'node:tls';
import { createRequire } from 'node:module';
import { fileURLToPath } from 'node:url';

const RACINE = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../..');
process.chdir(RACINE);
const RUN = path.join(RACINE, 'target', 'run');
const CP = 'target/medical-monitoring.jar:target/lib/*';
const URL = 'https://localhost:8443/';
const JVM = ['-Dstdout.encoding=UTF-8', '-Dstderr.encoding=UTF-8', '-cp', CP];
const pause = (ms) => new Promise((r) => setTimeout(r, ms));
const [cmd, ...args] = process.argv.slice(2);

function pidVivant(nom) {
  try {
    const pid = Number(fs.readFileSync(path.join(RUN, `${nom}.pid`), 'utf8'));
    process.kill(pid, 0);
    return pid;
  } catch { return null; }
}

function lancer(nom, classe, extra = []) {
  if (pidVivant(nom)) { console.log(`${nom} déjà lancé (pid ${pidVivant(nom)})`); return; }
  const log = fs.openSync(path.join(RUN, `${nom}.log`), 'a');
  const p = spawn('java', [...JVM, classe, ...extra], { detached: true, stdio: ['ignore', log, log] });
  fs.writeFileSync(path.join(RUN, `${nom}.pid`), String(p.pid));
  p.unref();
  console.log(`${nom} lancé (pid ${p.pid}), journal target/run/${nom}.log`);
}

async function sante() {
  const r = await fetch(URL + 'api/sante');
  return r.ok ? r.json() : `/api/sante absent de cette branche (HTTP ${r.status})`;
}

/** Appareils connectés selon le journal du simulateur (marche sur toutes les branches). */
function connectesSim() {
  try { return (fs.readFileSync(path.join(RUN, 'sim.log'), 'utf8').match(/APP-\S+ connect/g) || []).length; }
  catch { return 0; }
}

function psql(requete) {
  return execFileSync('psql', ['-h', 'localhost', '-U', 'medmon', '-d', 'medmon', '-c', requete],
    { env: { ...process.env, PGPASSWORD: 'medmon' } });
}

async function attendre(cond, quoi, ms = 30000) {
  const fin = Date.now() + ms;
  while (Date.now() < fin) {
    try { const v = await cond(); if (v) return v; } catch { /* pas encore prêt */ }
    await pause(500);
  }
  throw new Error(`délai dépassé : ${quoi}`);
}

function envoyerLignes(lignes, periodeMs) {
  return new Promise((ok, ko) => {
    const s = tls.connect({ host: 'localhost', port: 9443, rejectUnauthorized: false }, async () => {
      for (const [i, l] of lignes.entries()) {
        s.write(l() + '\n');
        if (i < lignes.length - 1) await pause(periodeMs);
      }
      s.end(); ok();
    });
    s.once('error', ko);
  });
}

// Certificat auto-signé : le fetch de Node doit l'accepter (comme le navigateur avec ignoreHTTPSErrors).
process.env.NODE_TLS_REJECT_UNAUTHORIZED = '0';
process.removeAllListeners('warning');

switch (cmd) {
  case 'up': {
    fs.mkdirSync(RUN, { recursive: true });
    if (!fs.existsSync('certs/serveur.p12')) execFileSync('./scripts/generer-certificat.sh', { stdio: 'inherit' });
    if (!fs.existsSync('target/medical-monitoring.jar'))
      execFileSync('mvn', ['-q', '-B', 'package', '-DskipTests'], { stdio: 'inherit' });
    lancer('app', 'com.medmon.app.Application');
    await attendre(async () => (await fetch(URL)).ok, 'tableau de bord sur :8443 (voir target/run/app.log)');
    const nb = Number(args[0] || 6);
    fs.writeFileSync(path.join(RUN, 'simulateur.properties'), `simulateur.nombreAppareils=${nb}\n`);
    fs.rmSync(path.join(RUN, 'sim.log'), { force: true });
    lancer('sim', 'com.medmon.simulateur.Simulateur', [path.join(RUN, 'simulateur.properties')]);
    await attendre(async () => connectesSim() >= nb, `${nb} appareils connectés (voir target/run/sim.log)`);
    console.log(`prêt : ${URL} · ${nb} appareils simulés connectés`);
    break;
  }
  case 'down':
    for (const nom of ['sim', 'app']) {
      const pid = pidVivant(nom);
      if (pid) { process.kill(-pid, 'SIGTERM'); console.log(`${nom} arrêté (pid ${pid})`); }
      fs.rmSync(path.join(RUN, `${nom}.pid`), { force: true });
    }
    break;
  case 'status':
    console.log(`app: ${pidVivant('app') ?? 'arrêtée'} · sim: ${pidVivant('sim') ?? 'arrêté'}`);
    try { const s = await sante(); console.log(typeof s === 'string' ? s : JSON.stringify(s)); }
    catch { console.log('tableau de bord injoignable'); }
    break;
  case 'reset':
    process.stdout.write(psql('TRUNCATE mesure, alerte'));
    break;
  case 'inject': {
    const [ch, bpm, s = '15'] = args;
    if (!ch || !bpm) throw new Error('usage : inject <chambre> <bpm> [secondes]');
    const ligne = () => `MESURE|v1|APP-${ch}|PAT-${ch}|${ch}|FREQUENCE_CARDIAQUE|${Number(bpm).toFixed(2)}|${Date.now()}`;
    await envoyerLignes(Array(Number(s)).fill(ligne), 1000);
    console.log(`${s} mesure(s) à ${bpm} bpm envoyées pour la chambre ${ch}`);
    break;
  }
  case 'raw':
    await envoyerLignes([() => args[0]], 0);
    console.log('ligne envoyée');
    break;
  case 'alerts': {
    const r = await fetch(URL + 'api/alertes/actives').catch((e) => { throw new Error(
      `${e.message} : le serveur coupe la connexion sur une erreur 500, voir target/run/app.log (souvent : faire \`reset\`)`); });
    console.log(JSON.stringify(await r.json(), null, 1));
    break;
  }
  case 'sql':
    process.stdout.write(psql(args[0]));
    break;
  case 'ss': {
    const [png, vue = 'ensemble'] = args;
    if (!png) throw new Error('usage : ss <fichier.png> [ensemble|journal|detail:<ch>|mobile]');
    const { chromium } = createRequire(import.meta.url)('playwright');
    const nav = await chromium.launch();
    const mobile = vue === 'mobile';
    const ctx = await nav.newContext({ ignoreHTTPSErrors: true, deviceScaleFactor: 2,
      viewport: mobile ? { width: 390, height: 844 } : { width: 1440, height: 900 } });
    const page = await ctx.newPage();
    const erreurs = [];
    page.on('pageerror', (e) => erreurs.push(e.message));
    await page.goto(URL);
    await page.locator('#connexion', { hasText: 'Temps réel' }).waitFor({ timeout: 15000 });
    await page.locator('.carte').first().waitFor({ timeout: 15000 });
    await pause(2500); // laisse les courbes de la dernière minute se remplir via SSE
    if (vue === 'journal') {
      await page.locator('.menu a[data-vue="journal"]').click();
      await page.locator('#vue-journal').waitFor();
    } else if (vue.startsWith('detail:')) {
      await page.locator(`.carte[data-chambre="${vue.slice(7)}"]`).click();
      await page.locator('#detail').waitFor();
      await pause(1000);
    }
    fs.mkdirSync(path.dirname(path.resolve(png)), { recursive: true });
    await page.screenshot({ path: png });
    console.log(`capture : ${png} · ${await page.locator('.carte').count()} cartes · connexion « ${
      (await page.locator('#connexion').innerText()).trim()} »${erreurs.length ? ` · erreurs JS : ${erreurs.join(' | ')}` : ''}`);
    await nav.close();
    break;
  }
  default:
    console.log(fs.readFileSync(fileURLToPath(import.meta.url), 'utf8').split('\n').slice(2, 19).join('\n'));
    process.exit(cmd ? 1 : 0);
}
