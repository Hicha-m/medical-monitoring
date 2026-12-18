/*
 * Parcours de test de bout en bout (A à Z) du poste de surveillance.
 *
 * Lance l'application et le simulateur, pilote un vrai navigateur (Playwright / Chromium),
 * injecte un appareil de test en TLS pour provoquer des alertes de façon déterministe,
 * et vérifie à chaque étape l'interface ET la base PostgreSQL. Enregistre une vidéo,
 * des captures et un rapport Markdown.
 *
 * Prérequis : `mvn package`, `./scripts/generer-certificat.sh`, PostgreSQL démarré, Playwright installé.
 * Usage     : node e2e/parcours.js [dossierSortie]
 */
'use strict';

const { chromium } = require('playwright');
const { spawn, execFileSync } = require('child_process');
const tls = require('tls');
const fs = require('fs');
const path = require('path');

const RACINE = path.resolve(__dirname, '..');
const SORTIE = path.resolve(process.argv[2] || path.join(RACINE, 'target', 'parcours'));
const CLASSPATH = `${RACINE}/target/medical-monitoring.jar:${RACINE}/target/lib/*`;
const URL = 'https://localhost:8443/';
const PORT_RECEPTION = 9443;
const DB = { hote: 'localhost', base: 'medmon', utilisateur: 'medmon', motDePasse: 'medmon' };

fs.mkdirSync(SORTIE, { recursive: true });
const resultats = [];
const erreursConsole = [];
let numeroCapture = 0;
const pause = (ms) => new Promise((r) => setTimeout(r, ms));

// ------------------------------------------------------------------ outils

function sql(requete) {
  return execFileSync('psql', ['-h', DB.hote, '-U', DB.utilisateur, '-d', DB.base, '-tAc', requete],
      { env: { ...process.env, PGPASSWORD: DB.motDePasse } }).toString().trim();
}

function lancerJava(classe, args = [], journal) {
  const p = spawn('java', ['-Dstdout.encoding=UTF-8', '-Dstderr.encoding=UTF-8', '-cp', CLASSPATH, classe, ...args],
      { cwd: RACINE, stdio: ['ignore', 'pipe', 'pipe'] });
  const flux = fs.createWriteStream(path.join(SORTIE, journal), { flags: 'a' });
  p.stdout.pipe(flux); p.stderr.pipe(flux);
  return p;
}

function arreter(p) {
  return new Promise((r) => {
    if (!p || p.exitCode !== null) return r();
    p.once('exit', r);
    p.kill('SIGTERM');
    setTimeout(() => { if (p.exitCode === null) p.kill('SIGKILL'); }, 5000);
  });
}

async function attendre(cond, description, delaiMs = 15000) {
  const debut = Date.now();
  let derniere;
  while (Date.now() - debut < delaiMs) {
    try { derniere = await cond(); if (derniere) return derniere; } catch (e) { derniere = e.message; }
    await pause(250);
  }
  throw new Error(`délai dépassé (${delaiMs / 1000} s) : ${description}`);
}

/** Appareil de test : connexion TLS directe au port de réception, comme un vrai appareil. */
class AppareilTest {
  constructor(id, patient, chambre) { Object.assign(this, { id, patient, chambre }); }
  connecter() {
    return new Promise((ok, ko) => {
      this.socket = tls.connect({ host: 'localhost', port: PORT_RECEPTION, rejectUnauthorized: false }, ok);
      this.socket.once('error', ko);
    });
  }
  brut(ligne) { this.socket.write(ligne + '\n'); }
  envoyer(fc) { this.brut(`MESURE|v1|${this.id}|${this.patient}|${this.chambre}|FREQUENCE_CARDIAQUE|${fc.toFixed(2)}|${Date.now()}`); }
  /** Envoie la même valeur chaque seconde (un appareil qui se tait passe « hors ligne »). */
  maintenir(fc) { this.arreterEnvoi(); this.envoyer(fc); this.minuterie = setInterval(() => this.envoyer(fc), 1000); }
  arreterEnvoi() { clearInterval(this.minuterie); }
  fermer() { this.arreterEnvoi(); this.socket?.end(); }
}

async function etape(nom, fn) {
  const debut = Date.now();
  process.stdout.write(`• ${nom} … `);
  try {
    const detail = await fn();
    resultats.push({ nom, ok: true, ms: Date.now() - debut, detail: detail || '' });
    console.log(`OK${detail ? ` (${detail})` : ''}`);
  } catch (e) {
    resultats.push({ nom, ok: false, ms: Date.now() - debut, detail: e.message });
    console.log(`ÉCHEC : ${e.message}`);
  }
}

async function capture(page, nom) {
  const fichier = `${String(++numeroCapture).padStart(2, '0')}-${nom}.png`;
  await page.screenshot({ path: path.join(SORTIE, fichier) });
  return fichier;
}

// ------------------------------------------------------------------ parcours

(async () => {
  const debutParcours = Date.now();
  // Base joignable ? Sinon inutile d'aller plus loin.
  try { sql('SELECT 1'); } catch (e) {
    console.error('PostgreSQL injoignable (docker compose up -d postgres ?) :', e.message);
    process.exit(2);
  }
  // Base propre pour un parcours reproductible.
  try { sql('TRUNCATE mesure, alerte'); } catch { /* tables créées au premier démarrage */ }
  const configSimu = path.join(SORTIE, 'simulateur.properties');
  fs.writeFileSync(configSimu, 'simulateur.nombreAppareils=6\nsimulateur.periodeMs=1000\nsimulateur.probabiliteAnomalie=0.03\n');

  let app = lancerJava('com.medmon.app.Application', [], 'application.log');
  let simu = null;
  const navigateur = await chromium.launch();
  const contexte = await navigateur.newContext({
    viewport: { width: 1440, height: 900 }, deviceScaleFactor: 2, ignoreHTTPSErrors: true,
    recordVideo: { dir: SORTIE, size: { width: 1440, height: 900 } },
  });
  const page = await contexte.newPage();
  page.on('console', (m) => { if (m.type() === 'error') erreursConsole.push(m.text()); });
  page.on('pageerror', (e) => erreursConsole.push(e.message));

  const texte = (sel) => page.locator(sel).first().innerText();
  const carte = (ch) => page.locator(`.carte[data-chambre="${ch}"]`);
  const classesCarte = (ch) => carte(ch).getAttribute('class');
  const appareil = new AppareilTest('APP-199', 'PAT-099', '199');

  await etape("1. Démarrage du poste : la page s'ouvre et se connecte en temps réel", async () => {
    await attendre(async () => {
      if (app.exitCode !== null) throw new Error("l'application s'est arrêtée, voir application.log");
      try { await page.goto(URL, { timeout: 2000 }); return true; } catch { return false; }
    }, 'page accessible', 20000);
    await attendre(async () => (await texte('#connexion')).includes('Temps réel'), 'indicateur « Temps réel »');
    await capture(page, 'poste-vide');
    return 'indicateur « Temps réel »';
  });

  await etape('2. Les 6 appareils simulés se connectent et chaque chambre apparaît', async () => {
    simu = lancerJava('com.medmon.simulateur.Simulateur', [configSimu], 'simulateur.log');
    await attendre(async () => (await page.locator('.carte').count()) >= 6, '6 cartes');
    await attendre(async () => (await texte('#kpi-appareils')) === '6', 'KPI 6 appareils en ligne');
    await pause(30000);   // laisse les courbes se remplir (30 s de données)
    await capture(page, 'six-chambres');
    return `${await page.locator('.carte').count()} cartes, ${await texte('#kpi-appareils')} appareils en ligne`;
  });

  await etape('3. Robustesse : une ligne invalide est rejetée sans couper la connexion', async () => {
    await appareil.connecter();
    appareil.brut('CECI N EST PAS UNE MESURE');
    appareil.brut('MESURE|v1|APP-199|PAT-099|199|INCONNU|12|0');
    appareil.maintenir(75);
    await attendre(async () => (await carte('199').count()) === 1, 'carte de la chambre 199');
    await attendre(async () => (await carte('199').locator('.valeur').innerText()) === '75', 'valeur 75');
    const enBase = Number(sql("SELECT count(*) FROM mesure WHERE patient_id='PAT-099'"));
    if (enBase < 1) throw new Error('aucune mesure PAT-099 en base');
    return `chambre 199 affichée à 75 bpm, ${enBase} mesure(s) en base`;
  });

  await etape('4. Tachycardie à 150 bpm : alerte HAUTE sur la carte, le bandeau, le badge et en base', async () => {
    appareil.maintenir(150);
    await attendre(async () => (await classesCarte('199')).includes('HAUTE'), 'carte 199 en HAUTE', 5000);
    await attendre(async () => (await texte('#liste-alertes')).includes('Ch. 199'), 'bandeau');
    const badge = await texte('#badge-alertes');
    const base = sql("SELECT niveau || ' ' || valeur_declenchement FROM alerte WHERE patient_id='PAT-099' AND fin IS NULL");
    if (!base.startsWith('HAUTE')) throw new Error(`base : « ${base} »`);
    await capture(page, 'alerte-haute');
    return `base : ${base} ; badge : ${badge}`;
  });

  await etape('5. Clic sur l’alerte du bandeau : le détail du patient s’ouvre avec sa tendance', async () => {
    await page.locator('#liste-alertes button[data-chambre="199"]').click();
    await attendre(async () => page.locator('#detail').isVisible(), 'tiroir visible');
    const titre = await texte('#detail-titre');
    if (titre !== 'PAT-099') throw new Error(`titre ${titre}`);
    await attendre(async () => page.locator('#detail-alerte').isVisible(), 'bloc alerte');
    await attendre(async () => (await texte('#detail-stats')).includes('Maximum'), 'statistiques');
    await pause(1500);
    await capture(page, 'detail-patient');
    return (await texte('#detail-stats')).replace(/\s+/g, ' ');
  });

  await etape('6. Changement de période (30 min) dans le détail', async () => {
    await page.locator('#detail-plages button[data-minutes="30"]').click();
    await attendre(async () => (await page.locator('#detail-plages button[data-minutes="30"]').getAttribute('aria-pressed')) === 'true', 'bouton 30 min');
    await pause(800);
    return 'période 30 min affichée';
  });

  await etape("7. Acquittement de l'alerte par le soignant", async () => {
    const avant = await texte('#badge-alertes').catch(() => '0');
    await page.locator('#detail-acquitter').click();
    await attendre(async () => (await texte('#detail-acquitter')) === 'Acquittée', 'bouton « Acquittée »');
    await attendre(async () => (await classesCarte('199')).includes('acquittee'), 'carte acquittée');
    const apres = (await page.locator('#badge-alertes').isVisible()) ? await texte('#badge-alertes') : '0';
    await capture(page, 'alerte-acquittee');
    return `badge ${avant} → ${apres}`;
  });

  await etape('8. Retour à la normale (72 bpm) : l’alerte se ferme partout', async () => {
    appareil.maintenir(72);
    await attendre(async () => !(await classesCarte('199')).includes('HAUTE'), 'carte 199 normale', 5000);
    const ouvertes = sql("SELECT count(*) FROM alerte WHERE patient_id='PAT-099' AND fin IS NULL");
    if (ouvertes !== '0') throw new Error(`${ouvertes} alerte(s) encore ouverte(s) en base`);
    await attendre(async () => (await texte('#detail-alertes')).includes('durée'), 'historique du patient');
    return 'alerte fermée en base et à l’écran';
  });

  await etape('9. Bradycardie à 40 bpm : alerte BASSE (ambre)', async () => {
    appareil.maintenir(40);
    await attendre(async () => (await classesCarte('199')).includes('BASSE'), 'carte 199 en BASSE', 5000);
    const base = sql("SELECT niveau FROM alerte WHERE patient_id='PAT-099' AND fin IS NULL");
    if (base !== 'BASSE') throw new Error(`base : ${base}`);
    await pause(1200);
    await capture(page, 'alerte-basse-detail');
    return 'alerte BASSE en base et à l’écran';
  });

  await etape('10. Fermeture du détail (Échap) et filtre « En alerte »', async () => {
    await page.keyboard.press('Escape');
    await attendre(async () => !(await page.locator('#detail').isVisible()), 'tiroir fermé');
    await page.locator('#filtres button[data-filtre="alerte"]').click();
    await pause(300);
    const visibles = await page.locator('.carte:visible').count();
    const enAlerte = await page.locator('.carte.HAUTE:visible, .carte.BASSE:visible').count();
    if (visibles !== enAlerte || visibles < 1) throw new Error(`${visibles} visibles dont ${enAlerte} en alerte`);
    await capture(page, 'filtre-en-alerte');
    await page.locator('#filtres button[data-filtre="toutes"]').click();
    return `${visibles} chambre(s) affichée(s), toutes en alerte`;
  });

  await etape('11. Journal des alertes : historique 24 h, cohérent avec la base', async () => {
    await page.locator('.menu a[data-vue="journal"]').click();
    await attendre(async () => page.locator('#vue-journal').isVisible(), 'vue journal');
    const lignes = await page.locator('#journal-corps tr').count();
    const enBase = Number(sql('SELECT count(*) FROM alerte'));
    if (lignes !== enBase) throw new Error(`${lignes} lignes affichées, ${enBase} en base`);
    await capture(page, 'journal');
    await page.locator('#journal-corps tr', { hasText: 'PAT-099' }).first().click();
    await attendre(async () => (await texte('#detail-titre')) === 'PAT-099', 'détail depuis le journal');
    await page.keyboard.press('Escape');
    await page.locator('.menu a[data-vue="ensemble"]').click();
    return `${lignes} alertes affichées = ${enBase} en base`;
  });

  await etape('12. Rechargement de la page : état et acquittements conservés', async () => {
    await page.reload();
    await attendre(async () => (await texte('#connexion')).includes('Temps réel'), 'reconnexion');
    await attendre(async () => (await classesCarte('199')).includes('BASSE'), 'alerte BASSE restaurée');
    return 'alerte en cours retrouvée après rechargement';
  });

  await etape('13. Appareil muet : la chambre passe « Hors ligne » après 5 s', async () => {
    appareil.arreterEnvoi();
    await attendre(async () => (await classesCarte('199')).includes('silencieuse'), 'carte 199 silencieuse', 10000);
    await capture(page, 'appareil-silencieux');
    return `KPI : ${await texte('#kpi-appareils')}${await texte('#kpi-appareils-total')} en ligne`;
  });

  await etape('14. Arrêt du simulateur : toutes les chambres passent hors ligne', async () => {
    await arreter(simu);
    await attendre(async () => (await texte('#kpi-appareils')) === '0', 'KPI 0 en ligne', 12000);
    return 'aucun appareil en ligne';
  });

  await etape('15. Redémarrage du simulateur : reconnexion automatique', async () => {
    simu = lancerJava('com.medmon.simulateur.Simulateur', [configSimu], 'simulateur.log');
    await attendre(async () => (await texte('#kpi-appareils')) === '6', '6 appareils en ligne', 20000);
    return '6 appareils de nouveau en ligne';
  });

  await etape('16. Panne et redémarrage du serveur : la page se reconnecte seule', async () => {
    await arreter(app);
    await attendre(async () => !(await texte('#connexion')).includes('Temps réel'), 'perte de connexion signalée', 10000);
    await capture(page, 'serveur-arrete');
    const pendant = await texte('#connexion');
    app = lancerJava('com.medmon.app.Application', [], 'application.log');
    await attendre(async () => (await texte('#connexion')).includes('Temps réel'), 'reconnexion', 40000);
    await attendre(async () => (await texte('#kpi-appareils')) === '6', 'appareils reconnectés', 20000);
    return `pendant la panne : « ${pendant} », puis reconnecté`;
  });

  await etape('17. Après redémarrage, l’alerte en cours est reprise par le serveur', async () => {
    appareil.fermer();
    await appareil.connecter();
    appareil.maintenir(72);
    await attendre(async () => sql("SELECT count(*) FROM alerte WHERE patient_id='PAT-099' AND fin IS NULL") === '0',
        'alerte BASSE fermée par le serveur redémarré', 8000);
    await attendre(async () => !(await classesCarte('199')).includes('BASSE'), 'carte 199 normale');
    return 'alerte d’avant la panne fermée normalement';
  });

  await etape('18. Affichage mobile', async () => {
    await page.setViewportSize({ width: 390, height: 844 });
    await pause(800);
    await capture(page, 'mobile');
    await page.setViewportSize({ width: 1440, height: 900 });
    return '390 × 844';
  });

  await etape('19. Aucune erreur JavaScript pendant tout le parcours', async () => {
    const vraies = erreursConsole.filter((e) => !/ERR_CONNECTION_REFUSED|Failed to load resource|EventSource/.test(e));
    if (vraies.length) throw new Error(vraies.join(' | '));
    return erreursConsole.length ? `${erreursConsole.length} erreur(s) réseau attendue(s) pendant la panne` : 'aucune';
  });

  // ------------------------------------------------------------------ fin
  await capture(page, 'fin');
  appareil.fermer();
  const video = page.video();
  await contexte.close();
  await navigateur.close();
  await arreter(simu);
  await arreter(app);
  let fichierVideo = '';
  if (video) {
    const brut = await video.path();
    fichierVideo = 'parcours.webm';
    fs.renameSync(brut, path.join(SORTIE, fichierVideo));
  }

  const ok = resultats.filter((r) => r.ok).length;
  const lignes = resultats.map((r) => `| ${r.ok ? '✅' : '❌'} | ${r.nom} | ${(r.ms / 1000).toFixed(1)} s | ${r.detail.replace(/\|/g, '\\|')} |`);
  const rapport = `# Parcours de test de A à Z\n\n${new Date().toLocaleString('fr-FR')} · ${ok}/${resultats.length} étapes réussies · ${((Date.now() - debutParcours) / 1000).toFixed(0)} s\n\n| | Étape | Durée | Détail |\n| --- | --- | --- | --- |\n${lignes.join('\n')}\n\nVidéo : ${fichierVideo}\n`;
  fs.writeFileSync(path.join(SORTIE, 'rapport.md'), rapport);
  console.log(`\n${ok}/${resultats.length} étapes réussies. Rapport : ${path.join(SORTIE, 'rapport.md')}`);
  process.exit(ok === resultats.length ? 0 : 1);
})().catch((e) => { console.error(e); process.exit(2); });
