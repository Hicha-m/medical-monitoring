/*
 * Profilage du chargement du tableau de bord : combien de temps avant que l'infirmière voie
 * TOUTES les informations de TOUS les patients, et où part ce temps.
 *
 * L'application doit déjà tourner (node .claude/skills/run-medical-monitoring/driver.mjs up 20).
 * Pour chaque latence réseau simulée (0 ms = même machine, 40 ms ≈ fibre + Cloudflare, 150 ms ≈ 4G / VPS lointain),
 * on ouvre la page plusieurs fois dans Chromium et on relève :
 *   - jalons : réponse HTML, flux SSE ouvert, première carte, toutes les cartes identifiées,
 *     toutes les cartes complètes (chaque chiffre affiché, courbes remplies) ;
 *   - chaque requête réseau (Resource Timing) : nombre par route, durée, attente dans la file du navigateur ;
 *   - tâches longues du fil principal (> 50 ms) ;
 *   - fraîcheur en direct : écart entre l'horodatage de la mesure (appareil) et son arrivée dans la page.
 *
 * Usage : node e2e/profilage-chargement.js [dossierSortie] [latences=0,40,150] [essais=3]
 * Sortie : resultats.json et rapport.md dans le dossier (par défaut target/profilage).
 */
'use strict';

const { chromium } = require('playwright');
const fs = require('fs');
const path = require('path');

process.env.NODE_TLS_REJECT_UNAUTHORIZED = '0';
const RACINE = path.resolve(__dirname, '..');
const SORTIE = path.resolve(process.argv[2] || path.join(RACINE, 'target', 'profilage'));
const LATENCES = (process.argv[3] || '0,40,150').split(',').map(Number);
const ESSAIS = Number(process.argv[4] || 3);
const BASE = process.env.MEDMON_URL || 'https://localhost:8443/';
const IDENTIFIANT = process.env.MEDMON_IDENTIFIANT || 'driver';
const MOTDEPASSE = process.env.MEDMON_MOTDEPASSE
    || fs.readFileSync(path.join(RACINE, 'target', 'run', 'compte.txt'), 'utf8').trim();
const DIRECT_MS = 10000;   // fraîcheur mesurée pendant 10 s une fois la page chargée

fs.mkdirSync(SORTIE, { recursive: true });
const pause = (ms) => new Promise((r) => setTimeout(r, ms));
const quantile = (xs, q) => { if (!xs.length) return null; const s = [...xs].sort((a, b) => a - b); return s[Math.min(s.length - 1, Math.floor(q * s.length))]; };
const moyenne = (xs) => xs.length ? xs.reduce((a, b) => a + b, 0) / xs.length : null;
const r0 = (x) => x == null ? '—' : Math.round(x);

/** Injecté avant le code de la page : espionne EventSource et suit les jalons à chaque image. */
function sonde() {
  const P = { jalons: {}, fraicheur: [], evenements: 0, longues: [] };
  window.__profil = P;
  performance.setResourceTimingBufferSize(100000);   // 250 par défaut : on perdrait des requêtes
  const noter = (nom) => { if (P.jalons[nom] == null) P.jalons[nom] = performance.now(); };
  const ES = window.EventSource;
  window.EventSource = function (...a) {
    const s = new ES(...a);
    s.addEventListener('open', () => noter('sseOuvert'));
    const mesure = (m) => { if (P.direct) P.fraicheur.push(Date.now() - m.horodatage); };
    s.addEventListener('mesure', (e) => { P.evenements++; if (!P.jalons.premiereMesureSse) noter('premiereMesureSse'); mesure(JSON.parse(e.data)); });
    s.addEventListener('mesures', (e) => { P.evenements++; if (!P.jalons.premiereMesureSse) noter('premiereMesureSse'); JSON.parse(e.data).forEach(mesure); });
    return s;
  };
  window.EventSource.prototype = ES.prototype;
  Object.assign(window.EventSource, { CONNECTING: 0, OPEN: 1, CLOSED: 2 });
  try {
    new PerformanceObserver((l) => { for (const e of l.getEntries()) P.longues.push({ debut: e.startTime, duree: e.duration }); })
        .observe({ type: 'longtask', buffered: true });
  } catch { /* navigateur sans longtask */ }
  const suivre = () => {
    const cartes = [...document.querySelectorAll('.carte')];
    if (cartes.length) {
      noter('premiereCarte');
      // Le bandeau des alertes peut repousser la grille sous l'écran : on la garde en vue, comme l'infirmière qui fait défiler.
      const g = document.getElementById('grille');
      if (g && g.getBoundingClientRect().top > 100) g.scrollIntoView();
      const identifiees = cartes.filter((c) => !c.classList.contains('non-identifie') && c.querySelector('.patient').textContent);
      // Complète : identité et chaque paramètre connu de la carte chiffré (certaines pathologies n'ont pas tous les paramètres).
      // Seules comptent les cartes à l'écran (1440 × 900) : c'est ce que voit l'infirmière en arrivant.
      const aLEcran = (c) => { const r = c.getBoundingClientRect(); return r.bottom > 0 && r.top < innerHeight; };
      const completes = identifiees.filter(aLEcran).filter((c) => {
        const vals = [...c.querySelectorAll('.parametre:not([hidden]) .valeur')];
        return vals.length > 0 && vals.every((v) => v.textContent !== '—');
      });
      // Historique des comptes : le jalon retenu est l'instant où le compte atteint sa valeur finale
      // (un appareil en panne ou un lit qui vient d'être attribué ne sera jamais complet).
      if (identifiees.length !== P.identifiees) (P.histoIdent ||= []).push([performance.now(), identifiees.length]);
      if (completes.length !== P.completes) (P.histoCompletes ||= []).push([performance.now(), completes.length]);
      P.cartes = cartes.length; P.identifiees = identifiees.length; P.completes = completes.length;
      P.aLEcran = cartes.filter(aLEcran).length;
    }
    requestAnimationFrame(suivre);
  };
  requestAnimationFrame(suivre);
}

async function connecter(navigateur) {
  const ctx = await navigateur.newContext({ ignoreHTTPSErrors: true, viewport: { width: 1440, height: 900 } });
  const page = await ctx.newPage();
  await page.goto(BASE + 'connexion.html');
  await page.fill('#identifiant', IDENTIFIANT);
  await page.fill('#motdepasse', MOTDEPASSE);
  await Promise.all([page.waitForURL((u) => !u.pathname.includes('connexion')), page.locator('button[type=submit]').click()]);
  const etat = await ctx.storageState();
  await ctx.close();
  return etat;
}

async function nombrePatients(etat) {
  const cookie = etat.cookies.map((c) => `${c.name}=${c.value}`).join('; ');
  const r = await fetch(BASE + 'api/sejours', { headers: { cookie } });
  return (await r.json()).length;
}

async function essai(navigateur, etat, latence, attendu) {
  const ctx = await navigateur.newContext({ ignoreHTTPSErrors: true, viewport: { width: 1440, height: 900 }, storageState: etat });
  await ctx.addInitScript(sonde);
  await ctx.addInitScript((n) => { window.__attendu = n; }, attendu);
  const page = await ctx.newPage();
  const cdp = await ctx.newCDPSession(page);
  await cdp.send('Network.enable');
  if (latence > 0) {
    await cdp.send('Network.emulateNetworkConditions', { offline: false, latency: latence, downloadThroughput: -1, uploadThroughput: -1 });
  }
  await cdp.send('Network.setCacheDisabled', { cacheDisabled: true });   // première visite (pas de cache)
  const erreurs = [];
  page.on('pageerror', (e) => erreurs.push(e.message));
  const profiler = process.env.PROFIL_CPU && latence === LATENCES[0];
  if (profiler) { await cdp.send('Profiler.enable'); await cdp.send('Profiler.setSamplingInterval', { interval: 200 }); await cdp.send('Profiler.start'); }
  const t0 = Date.now();
  await page.goto(BASE, { waitUntil: 'commit' });
  await page.evaluate((n) => { window.__profil.attendu = n; }, attendu);
  try {
    await page.waitForFunction(() => window.__profil.aLEcran > 0 && window.__profil.completes >= window.__profil.aLEcran, null, { timeout: 12000, polling: 100 });
  } catch { /* appareil en panne ou lit qui vient d'être attribué : on garde ce qui a été atteint */ }
  if (profiler) {
    const { profile } = await cdp.send('Profiler.stop');
    fs.writeFileSync(path.join(SORTIE, `chargement-${latence}ms.cpuprofile`), JSON.stringify(profile));
  }
  // Fraîcheur en direct.
  await page.evaluate(() => { window.__profil.direct = true; });
  await pause(DIRECT_MS);
  // Ouverture du détail d'un patient (10 min) puis passage à 1 h : temps jusqu'à la dernière réponse.
  const detail = {};
  for (const [nom, action] of [['detail10min', () => page.locator('#grille .carte').first().click()],
                               ['detail1h', () => page.locator('#detail-plages button[data-minutes="60"]').click()]]) {
    const t = await page.evaluate(() => performance.now());
    await action();
    await pause(4000);
    detail[nom] = await page.evaluate((t) => {
      const rs = performance.getEntriesByType('resource').filter((r) => r.startTime >= t && /(historique.*minutes=(?!1(&|$))|tendance)/.test(r.name));
      return rs.length ? { requetes: rs.length, ms: Math.max(...rs.map((r) => r.responseEnd)) - t } : null;
    }, t);
  }
  const profil = await page.evaluate(() => {
    const nav = performance.getEntriesByType('navigation')[0];
    const ressources = performance.getEntriesByType('resource').map((r) => ({
      nom: new URL(r.name).pathname + (new URL(r.name).search.includes('type=') ? '' : ''),
      url: r.name, debut: r.startTime, fin: r.responseEnd, duree: r.duration,
      attente: r.requestStart > 0 ? r.requestStart - r.startTime : null,   // file d'attente du navigateur + connexion
      serveur: r.responseStart > 0 && r.requestStart > 0 ? r.responseStart - r.requestStart : null,
      octets: r.encodedBodySize,
    }));
    const p = window.__profil;
    const atteint = (h, n) => (h || []).find(([, k]) => k >= n)?.[0] ?? null;
    p.jalons.toutesIdentifiees = atteint(p.histoIdent, Math.ceil(0.95 * p.identifiees));   // 95 % : un lit attribué tard ne compte pas
    p.jalons.completesFinal = atteint(p.histoCompletes, p.completes);
    return { nav: { ttfb: nav.responseStart, dom: nav.domContentLoadedEventEnd, charge: nav.loadEventEnd },
             jalons: p.jalons, cartes: p.cartes, aLEcran: p.aLEcran, identifiees: p.identifiees, completes: p.completes,
             fraicheur: p.fraicheur, evenements: p.evenements, longues: p.longues, ressources };
  });
  await ctx.close();
  return { latence, attendu, detail, dureeTotaleMs: Date.now() - t0, erreurs, ...profil };
}

function resumerRoutes(ressources) {
  const parRoute = new Map();
  for (const r of ressources) {
    const route = new URL(r.url).pathname;
    const x = parRoute.get(route) || { route, n: 0, durees: [], attentes: [], serveur: [], fin: 0, octets: 0 };
    x.n++; x.durees.push(r.duree); if (r.attente != null) x.attentes.push(r.attente);
    if (r.serveur != null) x.serveur.push(r.serveur);
    x.fin = Math.max(x.fin, r.fin); x.octets += r.octets || 0;
    parRoute.set(route, x);
  }
  return [...parRoute.values()].sort((a, b) => b.n - a.n);
}

(async () => {
  const navigateur = await chromium.launch();
  const etat = await connecter(navigateur);
  const attendu = await nombrePatients(etat);
  console.log(`${attendu} patients hospitalisés ; latences ${LATENCES.join(', ')} ms ; ${ESSAIS} essais chacune`);
  const resultats = [];
  for (const latence of LATENCES) {
    for (let i = 0; i < ESSAIS; i++) {
      const r = await essai(navigateur, etat, latence, attendu);
      resultats.push(r);
      const j = r.jalons;
      console.log(`latence ${latence} ms, essai ${i + 1} : SSE ${r0(j.sseOuvert)} ms · 1re carte ${r0(j.premiereCarte)} · identifiées ${r0(j.toutesIdentifiees)} · complètes ${r0(j.completesFinal)} ms (${r.completes}/${r.aLEcran} à l'écran) · ${r.ressources.length} requêtes · fraîcheur p50 ${r0(quantile(r.fraicheur, 0.5))} ms · détail ${r0(r.detail.detail10min?.ms)} ms / 1 h ${r0(r.detail.detail1h?.ms)} ms${r.erreurs.length ? ' · ERREURS ' + r.erreurs.join(' | ') : ''}`);
    }
  }
  await navigateur.close();
  fs.writeFileSync(path.join(SORTIE, 'resultats.json'), JSON.stringify(resultats, null, 1));

  // Rapport.
  let md = `# Profilage du chargement du tableau de bord\n\n${attendu} patients, ${ESSAIS} essais par latence, cache vide. Médianes des essais.\n\n`;
  md += '| Latence simulée | HTML reçu | SSE ouvert | 1re carte | 95 % identifiées | Écran complet (cartes visibles chiffrées) | Requêtes | Fraîcheur p50 / p95 | Tâches longues | Ouvrir le détail (10 min / 1 h) |\n|---|---|---|---|---|---|---|---|---|---|\n';
  for (const latence of LATENCES) {
    const rs = resultats.filter((r) => r.latence === latence);
    const med = (f) => r0(quantile(rs.map(f).filter((x) => x != null), 0.5));
    const fr = rs.flatMap((r) => r.fraicheur);
    md += `| ${latence} ms | ${med((r) => r.nav.ttfb)} ms | ${med((r) => r.jalons.sseOuvert)} ms | ${med((r) => r.jalons.premiereCarte)} ms | ${med((r) => r.jalons.toutesIdentifiees)} ms | ${med((r) => r.jalons.completesFinal)} ms | ${med((r) => r.ressources.length)} | ${r0(quantile(fr, 0.5))} / ${r0(quantile(fr, 0.95))} ms | ${med((r) => r.longues.length)} (${med((r) => r.longues.reduce((a, l) => a + l.duree, 0))} ms) | ${med((r) => r.detail.detail10min?.ms)} / ${med((r) => r.detail.detail1h?.ms)} ms |\n`;
  }
  for (const latence of LATENCES) {
    const r = resultats.filter((x) => x.latence === latence).at(-1);
    md += `\n## Requêtes à ${latence} ms (dernier essai)\n\n| Route | Nombre | Durée moy. | Attente moy. avant envoi | Temps serveur moy. | Dernière finie à |\n|---|---|---|---|---|---|\n`;
    for (const x of resumerRoutes(r.ressources)) {
      md += `| ${x.route} | ${x.n} | ${r0(moyenne(x.durees))} ms | ${r0(moyenne(x.attentes))} ms | ${r0(moyenne(x.serveur))} ms | ${r0(x.fin)} ms |\n`;
    }
  }
  fs.writeFileSync(path.join(SORTIE, 'rapport.md'), md);
  console.log(`\n${md}\nrapport : ${path.join(SORTIE, 'rapport.md')}`);
})().catch((e) => { console.error(e); process.exit(1); });
