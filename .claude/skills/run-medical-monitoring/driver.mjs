#!/usr/bin/env node
/*
 * Pilote du poste de surveillance medical-monitoring, pour un agent sans écran.
 *
 *   node .claude/skills/run-medical-monitoring/driver.mjs <commande> [args]
 *
 *   up [nbAppareils] [clé=valeur...]  compile si besoin, lance l'application + le simulateur en arrière-plan
 *                            (clés du simulateur, ex. simulateur.sejours.acceleration=720 : un jour en 2 min)
 *   down                     arrête ce que `up` a lancé
 *   status                   processus vivants + /api/sante (si la branche l'a)
 *   reset                    vide les tables mesure et alerte (à faire après un changement de branche)
 *   inject <ch> <val> [s] [TYPE]  appareil de test TLS (APP-<ch>/PAT-<ch>, son propre certificat) : <val> chaque seconde
 *                            pendant s (déf. 15) ; TYPE = FREQUENCE_CARDIAQUE (déf.), SATURATION_OXYGENE, PRESSION_SYSTOLIQUE...
 *   raw "<ligne>"            envoie une ligne brute du protocole (tester le rejet d'une ligne invalide)
 *   alerts                   GET /api/alertes/actives (avec la session du compte « driver »)
 *   ack <ch>                 acquitte les alertes actives de la chambre (POST /api/alertes/acquitter)
 *   audit                    GET /api/audit : journal d'audit (avec le compte administrateur « driver-admin »)
 *   ss <png> [vue]           capture du tableau de bord. vue : ensemble (déf.) | journal | detail:<ch> | mobile | admin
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
const MDP_TLS = 'changeit';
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

/** Mot de passe d'un des deux comptes du pilote (créés par `up` dans config/comptes.properties). */
function motDePasse(compte) {
  const f = path.join(RUN, `${compte}.txt`);
  if (!fs.existsSync(f)) throw new Error(`compte « ${compte} » absent : lancer \`up\` d'abord`);
  return fs.readFileSync(f, 'utf8').trim();
}

/** Crée « driver » (médecin) et « driver-admin » (administrateur) s'ils manquent ; mots de passe dans target/run/. */
function creerComptes() {
  const comptes = 'config/comptes.properties';
  for (const [compte, role] of [['driver', 'medecin'], ['driver-admin', 'admin']]) {
    const f = path.join(RUN, `${compte}.txt`);
    if (fs.existsSync(f) && fs.existsSync(comptes) && fs.readFileSync(comptes, 'utf8').includes(`\n${compte}=`)) continue;
    const mdp = [...crypto.getRandomValues(new Uint8Array(18))].map((o) => o.toString(16).padStart(2, '0')).join('');
    execFileSync('java', [...JVM, 'com.medmon.securite.OutilCompte', compte, comptes, role], { input: mdp + '\n' });
    fs.writeFileSync(f, mdp, { mode: 0o600 });
  }
}

const cookies = {};
/** Ouvre une session (comme le formulaire de connexion) et renvoie le cookie. */
async function session(compte = 'driver') {
  if (cookies[compte]) return cookies[compte];
  const r = await fetch(URL + 'api/connexion', { method: 'POST', redirect: 'manual',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body: `identifiant=${compte}&motdepasse=${encodeURIComponent(motDePasse(compte))}` });
  const c = (r.headers.get('set-cookie') || '').split(';')[0];
  if (!c.includes('=') || c.endsWith('=')) throw new Error(`connexion refusée (HTTP ${r.status}, ${r.headers.get('location')})`);
  return (cookies[compte] = c);
}
const api = async (chemin, options = {}, compte = 'driver') =>
  fetch(URL + chemin, { ...options, headers: { ...(options.headers || {}), Cookie: await session(compte) } });

/** Certificat TLS d'un appareil de test (CN = APP-<ch>), signé par l'autorité de développement si absent. */
function certificatAppareil(id) {
  const f = `certs/appareils/${id}.p12`;
  if (fs.existsSync(f)) return f;
  const kt = (...a) => execFileSync('keytool', ['-noprompt', '-storetype', 'PKCS12', '-storepass', MDP_TLS, '-keypass', MDP_TLS, ...a], { stdio: 'pipe' });
  const tmp = fs.mkdtempSync(path.join(RUN, 'cert-'));
  kt('-genkeypair', '-alias', 'cle', '-keyalg', 'EC', '-groupname', 'secp256r1', '-validity', '30',
    '-dname', `CN=${id}, OU=Dev, O=MedMon, C=FR`, '-keystore', f);
  kt('-certreq', '-alias', 'cle', '-keystore', f, '-file', path.join(tmp, 'req.csr'));
  kt('-gencert', '-alias', 'autorite', '-keystore', 'certs/autorite-privee.p12', '-infile', path.join(tmp, 'req.csr'),
    '-outfile', path.join(tmp, 'cert.crt'), '-validity', '30', '-ext', 'EKU=clientAuth');
  kt('-importcert', '-alias', 'autorite', '-file', 'certs/autorite.crt', '-keystore', f);
  kt('-importcert', '-alias', 'cle', '-file', path.join(tmp, 'cert.crt'), '-keystore', f);
  fs.rmSync(tmp, { recursive: true, force: true });
  return f;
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

/** Envoie des lignes en TLS mutuel avec le certificat de l'appareil <id> (le serveur vérifie CN = appareilId). */
function envoyerLignes(lignes, periodeMs, id = 'APP-199') {
  const pfx = fs.readFileSync(certificatAppareil(id));
  return new Promise((ok, ko) => {
    const s = tls.connect({ host: 'localhost', port: 9443, rejectUnauthorized: false, pfx, passphrase: MDP_TLS }, async () => {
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
    const nb = Number(args[0] || 6);
    // Un certificat par appareil, plus celui du SIH (admissions et sorties) : régénérés s'il en manque.
    if (!fs.existsSync('certs/serveur.p12') || !fs.existsSync('certs/appareils/SIH.p12')
        || !fs.existsSync(`certs/appareils/APP-${String(100 + nb).padStart(3, '0')}.p12`)) {
      execFileSync('./scripts/generer-certificat.sh', [String(nb)], { stdio: 'inherit' });
    }
    if (!fs.existsSync('target/medical-monitoring.jar'))
      execFileSync('mvn', ['-q', '-B', 'package', '-DskipTests'], { stdio: 'inherit' });
    creerComptes();
    lancer('app', 'com.medmon.app.Application');
    await attendre(async () => (await fetch(URL)).ok, 'tableau de bord sur :8443 (voir target/run/app.log)');
    fs.writeFileSync(path.join(RUN, 'simulateur.properties'),
      [`simulateur.nombreAppareils=${nb}`, ...args.slice(1).filter((a) => a.includes('='))].join('\n') + '\n');
    fs.rmSync(path.join(RUN, 'sim.log'), { force: true });
    lancer('sim', 'com.medmon.simulateur.Simulateur', [path.join(RUN, 'simulateur.properties')]);
    // Les lits vides (moniteur en veille) ne se connectent pas : on attend les lits occupés.
    const occupes = () => (fs.readFileSync(path.join(RUN, 'sim.log'), 'utf8').match(/Admission chambre/g) || []).length;
    await attendre(async () => { const o = occupes(); return connectesSim() >= (o || nb); },
      `appareils des lits occupés connectés (voir target/run/sim.log)`);
    console.log(`prêt : ${URL} · ${connectesSim()} appareils connectés sur ${nb} lits`);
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
    console.log('Redémarrer l\'application (down puis up) : elle garde en mémoire les alertes et les attaches appareil → patient.');
    break;
  case 'inject': {
    const [ch, bpm, s = '15', type = 'FREQUENCE_CARDIAQUE'] = args;
    if (!ch || !bpm) throw new Error('usage : inject <chambre> <valeur> [secondes] [TYPE]');
    const ligne = () => `MESURE|v1|APP-${ch}|PAT-${ch}|${ch}|${type}|${Number(bpm).toFixed(2)}|${Date.now()}`;
    await envoyerLignes(Array(Number(s)).fill(ligne), 1000, `APP-${ch}`);
    console.log(`${s} mesure(s) ${type} à ${bpm} envoyées pour la chambre ${ch}`);
    break;
  }
  case 'raw':
    await envoyerLignes([() => args[0]], 0);
    console.log('ligne envoyée');
    break;
  case 'alerts': {
    const r = await api('api/alertes/actives').catch((e) => { throw new Error(
      `${e.message} : le serveur coupe la connexion sur une erreur 500, voir target/run/app.log (souvent : faire \`reset\`)`); });
    console.log(JSON.stringify(await r.json(), null, 1));
    break;
  }
  case 'ack': {
    const ch = args[0];
    if (!ch) throw new Error('usage : ack <chambre>');
    const actives = (await (await api('api/alertes/actives')).json()).filter((a) => a.chambre === ch && a.id != null);
    for (const a of actives) {
      const r = await api('api/alertes/acquitter', { method: 'POST', body: `id=${a.id}`,
        headers: { 'Content-Type': 'application/x-www-form-urlencoded', 'X-Medmon-Action': '1' } });
      console.log(`alerte ${a.id} : HTTP ${r.status} ${await r.text()}`);
    }
    if (!actives.length) console.log(`aucune alerte active chambre ${ch}`);
    break;
  }
  case 'audit':
    console.log(JSON.stringify(await (await api('api/audit', {}, 'driver-admin')).json(), null, 1));
    break;
  case 'sql':
    process.stdout.write(psql(args[0]));
    break;
  case 'ss': {
    const [png, vue = 'ensemble'] = args;
    if (!png) throw new Error('usage : ss <fichier.png> [ensemble|journal|detail:<ch>|mobile|admin]');
    const { chromium } = createRequire(import.meta.url)('playwright');
    const nav = await chromium.launch();
    const mobile = vue === 'mobile';
    const ctx = await nav.newContext({ ignoreHTTPSErrors: true, deviceScaleFactor: 2,
      viewport: mobile ? { width: 390, height: 844 } : { width: 1440, height: 900 } });
    const page = await ctx.newPage();
    const erreurs = [];
    page.on('pageerror', (e) => erreurs.push(e.message));
    await page.goto(URL);
    if (page.url().includes('connexion.html')) {   // connexion des soignants exigée : on passe par le vrai formulaire
      const compte = vue === 'admin' ? 'driver-admin' : 'driver';
      await page.fill('#identifiant', compte);
      await page.fill('#motdepasse', motDePasse(compte));
      await Promise.all([page.waitForURL((u) => !u.pathname.includes('connexion')), page.locator('button[type=submit]').click()]);
    }
    if (vue === 'admin') {
      await page.locator('#connectes tr').first().waitFor({ timeout: 15000 });
      await page.screenshot({ path: png, fullPage: true });
      console.log(`capture : ${png}${erreurs.length ? ` · erreurs JS : ${erreurs.join(' | ')}` : ''}`);
      await nav.close();
      break;
    }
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
