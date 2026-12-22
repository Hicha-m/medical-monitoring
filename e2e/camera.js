/*
 * Montage en direct de plusieurs pages Playwright dans une seule vidéo, comme une régie de télévision :
 * une seule page est « à l'antenne » à la fois, avec une légende sous l'image et la bande-son des alarmes.
 *
 * Les images viennent du navigateur (Page.startScreencast), pas de recordVideo : on choisit la qualité, et le temps
 * hors antenne n'entre pas dans la vidéo. Demande ffmpeg ; sans lui, le parcours se joue sans vidéo.
 */
'use strict';

const { spawn, execFileSync } = require('child_process');
const fs = require('fs');
const path = require('path');

const IPS = 20;
const LARGEUR = 1920, HAUTEUR_PAGE = 1000, HAUTEUR_LEGENDE = 80;

function ffmpegPresent() {
  try { execFileSync('ffmpeg', ['-version'], { stdio: 'ignore' }); return true; } catch { return false; }
}

/** Dimensions lues dans l'en-tête d'un JPEG (marqueur SOF). */
function dimensions(jpeg) {
  for (let i = 2; i < jpeg.length; i += 2 + jpeg.readUInt16BE(i + 2)) {
    if (jpeg[i + 1] >= 0xC0 && jpeg[i + 1] <= 0xC2) return `${jpeg.readUInt16BE(i + 7)}x${jpeg.readUInt16BE(i + 5)}`;
  }
  return null;
}

/**
 * Réglages du navigateur : page de 1440 × 750 affichée à l'échelle 4/3, donc filmée nette en 1920 × 1000. Sans l'option
 * de lancement, Chromium ne filme qu'en 1440 × 750 même avec deviceScaleFactor.
 */
const NAVIGATEUR = { args: [`--force-device-scale-factor=${LARGEUR / 1440}`] };
const ECRAN = { viewport: { width: 1440, height: HAUTEUR_PAGE * 1440 / LARGEUR }, deviceScaleFactor: LARGEUR / 1440 };

class Montage {
  constructor(dossier) {
    this.dossier = path.join(dossier, 'montage');
    this.actif = ffmpegPresent();
    this.images = new Map();     // page → dernière image JPEG
    this.plans = [];             // { legende, debut (s de vidéo), de (heure réelle), a }
    this.ecrites = 0;
    this.enCours = null;
    if (!this.actif) return;
    fs.mkdirSync(this.dossier, { recursive: true });
    this.brut = path.join(this.dossier, 'images.mkv');
    this.ffmpeg = spawn('ffmpeg', ['-y', '-loglevel', 'error', '-f', 'image2pipe', '-framerate', String(IPS), '-c:v', 'mjpeg',
      '-i', '-', '-c', 'copy', this.brut], { stdio: ['pipe', 'inherit', 'inherit'] });
    this.minuterie = setInterval(() => this.avancer(), 1000 / IPS);
  }

  /** Suit une page : la dernière image est toujours prête, même hors antenne. */
  async suivre(page) {
    if (!this.actif) return;
    const cdp = await page.context().newCDPSession(page);
    cdp.on('Page.screencastFrame', (f) => {
      const image = Buffer.from(f.data, 'base64');
      // Une image d'une autre taille (il en sort pendant une capture d'écran) ferait dérailler ffmpeg : ignorée.
      if (dimensions(image) === `${LARGEUR}x${HAUTEUR_PAGE}`) this.images.set(page, image);
      // Accusé retardé : 20 images par seconde suffisent, inutile de charger le navigateur pour 60.
      setTimeout(() => cdp.send('Page.screencastFrameAck', { sessionId: f.sessionId }).catch(() => {}), 1000 / IPS - 10);
    });
    await cdp.send('Page.startScreencast', { format: 'jpeg', quality: 85, maxWidth: LARGEUR, maxHeight: HAUTEUR_PAGE });
  }

  get duree() { return this.ecrites / IPS; }

  /** Met une page à l'antenne avec sa légende. */
  antenne(page, legende) {
    if (!this.actif) return;
    this.coupe();
    this.enCours = { page, legende, debut: this.duree, de: Date.now(), images: 0 };
    this.plans.push(this.enCours);
  }

  /** Hors antenne : le temps qui suit (une attente) n'est pas dans la vidéo. */
  coupe() {
    if (!this.enCours) return;
    this.avancer();
    this.enCours.a = Date.now();
    this.enCours = null;
  }

  avancer() {
    const p = this.enCours;
    if (!p) return;
    const image = this.images.get(p.page);
    if (!image) return;
    // Nombre d'images calculé sur l'heure, pas sur les tours de minuterie : la vidéo reste à la vitesse réelle.
    const voulues = Math.floor((Date.now() - p.de) / 1000 * IPS);
    while (p.images < voulues) { this.ffmpeg.stdin.write(image); p.images++; this.ecrites++; }
  }

  /** Place dans la vidéo un instant réel ; null s'il est hors antenne. */
  instantVideo(ms) {
    const p = this.plans.find((x) => ms >= x.de && ms < x.a);
    return p ? p.debut + (ms - p.de) / 1000 : null;
  }

  /**
   * Bande-son : l'enregistrement d'écran n'a pas de son. Les alarmes sont rejouées par le même synthétiseur que
   * l'application (alarme.js), aux instants où la page les a vraiment déclenchées (window.medmonSons).
   */
  async bandeSon(page, sons) {
    const instants = sons.map((s) => ({ motif: s.motif, t: this.instantVideo(s.a) })).filter((s) => s.t != null);
    const base64 = await page.evaluate(async ({ instants, duree }) => {
      const taux = 24000;
      const ctx = new OfflineAudioContext(1, Math.ceil(duree * taux), taux);
      for (const s of instants) window.MedmonAlarme.programmer(ctx, s.motif, s.t);
      const voie = (await ctx.startRendering()).getChannelData(0);
      const pcm = new Uint8Array(Int16Array.from(voie, (v) => Math.max(-1, Math.min(1, v)) * 32767).buffer);
      let texte = '';
      for (let i = 0; i < pcm.length; i += 32768) texte += String.fromCharCode(...pcm.subarray(i, i + 32768));
      return btoa(texte);
    }, { instants, duree: this.duree });
    fs.writeFileSync(path.join(this.dossier, 'son.pcm'), Buffer.from(base64, 'base64'));
    return instants.length;
  }

  /** Assemble images, légendes et son. À appeler une fois les pages devenues inutiles. */
  async terminer(navigateur, sortie) {
    if (!this.actif) return null;
    this.coupe();
    clearInterval(this.minuterie);
    await new Promise((ok) => { this.ffmpeg.once('close', ok); this.ffmpeg.stdin.end(); });

    const page = await navigateur.newPage({ viewport: { width: LARGEUR, height: HAUTEUR_LEGENDE }, deviceScaleFactor: 1 });
    let liste = '';
    for (const [i, p] of this.plans.entries()) {
      if (!p.images) continue;
      await page.setContent('<body style="margin:0;height:80px;background:#10131a;color:#f2f4f8;display:flex;align-items:center;'
        + 'padding:0 36px;box-sizing:border-box;font:600 27px Inter,system-ui,sans-serif;border-top:2px solid #2b3242"><span></span></body>');
      await page.locator('span').evaluate((s, t) => { s.textContent = t; }, p.legende);
      const png = `legende-${i}.png`;
      await page.screenshot({ path: path.join(this.dossier, png) });
      liste += `file '${png}'\nduration ${p.images / IPS}\n`;
      this.derniere = png;
    }
    await page.close();
    fs.writeFileSync(path.join(this.dossier, 'legendes.txt'), `${liste}file '${this.derniere}'\n`);
    execFileSync('ffmpeg', ['-y', '-loglevel', 'error', '-i', this.brut,
      '-f', 'concat', '-i', path.join(this.dossier, 'legendes.txt'),
      '-f', 's16le', '-ar', '24000', '-ac', '1', '-i', path.join(this.dossier, 'son.pcm'),
      '-filter_complex', `[0:v]setsar=1[p];[1:v]fps=${IPS},setsar=1[l];[p][l]vstack=shortest=1,format=yuv420p[v]`,
      '-map', '[v]', '-map', '2:a', '-c:v', 'libx264', '-preset', 'veryfast', '-crf', '22', '-c:a', 'aac', '-b:a', '96k',
      '-t', String(this.duree), '-movflags', '+faststart', sortie], { stdio: 'inherit' });
    if (!process.env.GARDER_MONTAGE) fs.rmSync(this.dossier, { recursive: true, force: true });
    return sortie;
  }
}

module.exports = { Montage, NAVIGATEUR, ECRAN };
