/*
 * Alarme sonore du poste de surveillance (ADR 0023). Sons synthétisés par le navigateur (Web Audio) : aucun fichier.
 *
 * Trois motifs, inspirés de la norme des alarmes médicales IEC 60601-1-8 (nombre d'impulsions, son fondamental entre
 * 150 et 1000 Hz avec au moins quatre harmoniques) ; ils n'en revendiquent pas la conformité :
 *   - critique      : 10 impulsions rapides, répétées tant que personne n'acquitte ;
 *   - avertissement : 3 impulsions, une seule fois à l'ouverture, puis répétées si l'alerte est escaladée ;
 *   - technique     : 2 impulsions graves (signal perdu), même règle.
 * Un seul motif à la fois, le plus urgent : dix alertes ne font pas dix sonneries superposées (fatigue d'alarme).
 *
 * La pause (2 minutes) fait taire cet écran, jamais l'affichage. Une nouvelle alerte critique y met fin.
 */
(() => {
  'use strict';

  const PAUSE_MS = 120000;
  const NOTE = { la3: 220, mi4: 329.63, la4: 440, do5: 554.37, mi5: 659.26, la5: 880 };
  /** Impulsions : [départ (s), fréquence (Hz), durée (s)]. */
  const salve = (t) => [[t, NOTE.mi5], [t + 0.15, NOTE.mi5], [t + 0.3, NOTE.mi5], [t + 0.6, NOTE.la5], [t + 0.75, NOTE.la5]]
      .map(([d, f]) => [d, f, 0.1]);
  const MOTIFS = {
    critique: [...salve(0), ...salve(1.25)],
    avertissement: [[0, NOTE.la4, 0.18], [0.28, NOTE.do5, 0.18], [0.56, NOTE.mi5, 0.18]],
    technique: [[0, NOTE.mi4, 0.2], [0.35, NOTE.la3, 0.2]],
  };
  /** Intervalle entre deux répétitions (ms), normal et après escalade ; null : une seule fois. */
  const REPETITION = {
    critique: [10000, 5000],
    avertissement: [null, 15000],
    technique: [null, 30000],
  };
  const ORDRE = ['critique', 'avertissement', 'technique'];
  const AMPLITUDES = [1, 0.5, 0.35, 0.25, 0.18];   // fondamental et quatre harmoniques

  /** Programme un motif sur un contexte audio (temps réel, ou hors ligne pour en faire un fichier). */
  function programmer(ctx, motif, quand) {
    for (const [depart, frequence, duree] of MOTIFS[motif]) {
      const enveloppe = ctx.createGain();
      const t = quand + depart;
      enveloppe.gain.setValueAtTime(0, t);
      enveloppe.gain.linearRampToValueAtTime(0.16, t + 0.015);   // montée douce : pas de claquement
      enveloppe.gain.setValueAtTime(0.16, t + duree - 0.03);
      enveloppe.gain.linearRampToValueAtTime(0, t + duree);
      enveloppe.connect(ctx.destination);
      AMPLITUDES.forEach((a, i) => {
        const o = ctx.createOscillator();
        const g = ctx.createGain();
        o.frequency.value = frequence * (i + 1);
        g.gain.value = a;
        o.connect(g).connect(enveloppe);
        o.start(t);
        o.stop(t + duree);
      });
    }
  }

  /**
   * @param bouton         bouton de l'en-tête (état du son, pause)
   * @param annoncer       fonction (texte) pour les lecteurs d'écran
   */
  function creer({ bouton, annoncer = () => {} }) {
    const Contexte = window.AudioContext || window.webkitAudioContext;
    const ctx = Contexte ? new Contexte() : null;
    const texte = bouton.querySelector('.son-texte');
    /** clé -> { motif, escalade } : alertes en cours sans acquittement. */
    let enCours = new Map();
    let amorcee = false;
    let pauseJusqua = 0;
    const dernier = { motif: null, a: 0 };

    const bloque = () => !ctx || ctx.state !== 'running';
    const enPause = () => Date.now() < pauseJusqua;

    function jouer(motif) {
      if (bloque() || enPause()) return;
      programmer(ctx, motif, ctx.currentTime + 0.02);
      dernier.motif = motif;
      dernier.a = Date.now();
      window.medmonSons.push({ motif, a: dernier.a });
      if (window.medmonSons.length > 500) window.medmonSons.shift();
    }

    /**
     * Nouvel état des alertes sans acquittement.
     * @param liste [{ cle, motif, escalade }]
     * @param initial true : photo au chargement ; les avertissements déjà là ne sonnent pas de nouveau
     */
    function mettreAJour(liste, initial = false) {
      const avant = enCours;
      enCours = new Map(liste.map((a) => [a.cle, a]));
      const silencieux = initial || !amorcee;
      if (initial) amorcee = true;
      let aJouer = null;
      for (const a of liste) {
        const connue = avant.get(a.cle);
        const nouvelle = !connue && !silencieux;
        if (nouvelle && a.motif === 'critique') pauseJusqua = 0;
        if (nouvelle || (connue && a.escalade > connue.escalade)) {
          if (aJouer == null || ORDRE.indexOf(a.motif) < ORDRE.indexOf(aJouer)) aJouer = a.motif;
        }
      }
      // Une sonnerie plus urgente que la dernière passe tout de suite ; sinon on laisse finir la précédente.
      if (aJouer && (Date.now() - dernier.a > 2500 || ORDRE.indexOf(aJouer) < ORDRE.indexOf(dernier.motif))) jouer(aJouer);
      afficher();
    }

    function repeter() {
      for (const motif of ORDRE) {
        const l = [...enCours.values()].filter((a) => a.motif === motif);
        if (!l.length) continue;
        const intervalle = REPETITION[motif][l.some((a) => a.escalade > 0) ? 1 : 0];
        if (intervalle == null) continue;
        if (Date.now() - dernier.a >= intervalle) jouer(motif);
        return;   // le plus urgent seulement
      }
    }

    function afficher() {
      const etat = bloque() ? 'bloque' : enPause() ? 'pause' : 'actif';
      if (bouton.dataset.etat !== etat) bouton.dataset.etat = etat;
      const reste = Math.ceil((pauseJusqua - Date.now()) / 1000);
      const t = !ctx ? 'Son indisponible' : etat === 'bloque' ? 'Activer le son'
        : etat === 'pause' ? `Son en pause ${Math.floor(reste / 60)}:${String(reste % 60).padStart(2, '0')}` : 'Son actif';
      if (texte.textContent !== t) texte.textContent = t;
      bouton.title = etat === 'bloque' ? 'Le navigateur attend un clic avant d\'autoriser le son'
        : etat === 'pause' ? 'Reprendre le son' : 'Couper le son de cet écran pendant 2 minutes';
    }

    const debloquer = () => ctx?.resume().then(afficher, () => {});
    // Règle des navigateurs : pas de son avant un premier geste. N'importe quel clic ou touche convient.
    for (const e of ['pointerdown', 'keydown']) document.addEventListener(e, () => { if (bloque()) debloquer(); }, true);

    let etaitBloque = false;
    bouton.addEventListener('pointerdown', () => { etaitBloque = bloque(); }, true);
    bouton.addEventListener('click', () => {
      if (etaitBloque || bloque()) { etaitBloque = false; debloquer(); return; }   // ce clic sert à activer
      pauseJusqua = enPause() ? 0 : Date.now() + PAUSE_MS;
      annoncer(enPause() ? 'Son en pause pendant 2 minutes' : 'Son actif');
      afficher();
    });

    setInterval(() => { repeter(); afficher(); }, 500);
    afficher();
    return { mettreAJour };
  }

  /** Dernières sonneries jouées [{ motif, a }] : lues par le parcours de test. */
  window.medmonSons = [];
  window.MedmonAlarme = { creer, programmer };
})();
