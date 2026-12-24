/*
 * MedMon · courbes ECG et pouls en direct dans le dossier ouvert (ADR 0030).
 *
 * Flux : /api/ondes?patient=IPP (SSE), ouvert avec le dossier et fermé avec lui. Chaque événement « onde » porte un
 * morceau de courbe : { type, debut (ms), pas (ms), v (octets en base64) }.
 *
 * Tracé en balayage, comme un moniteur de chevet : la courbe reste en place, une barre d'effacement avance de gauche à
 * droite. Un morceau manquant laisse un vide : on ne relie jamais deux points séparés par une perte.
 */
window.MedmonOndes = (() => {
  'use strict';

  const FENETRE_MS = 6000;
  const EFFACEMENT_MS = 250;        // vide devant la tête du tracé
  const MARGE_MS = 120;             // réserve contre les irrégularités du réseau
  const ECART_NET_MS = 400;
  const SANS_SIGNAL_MS = 2500;
  const IMAGE_MIN_MS = 1000 / 30;   // comme le reste de la page
  const ATTENTE_REOUVERTURE_MS = 3000;

  /** Échelle verticale fixe : une onde qui rétrécit doit se voir. min et max en octets (ECG : 128 = 0 mV, 50 par mV). */
  const ECHELLES = { ECG: { min: 98, max: 198 }, POULS: { min: 0, max: 240 } };

  function creer({ ecg, pouls, etat }) {
    const css = getComputedStyle(document.documentElement);
    const traces = {
      ECG: { canvas: ecg, couleur: getComputedStyle(ecg.parentElement).getPropertyValue('--couleur-onde').trim(), morceaux: [] },
      POULS: { canvas: pouls, couleur: getComputedStyle(pouls.parentElement).getPropertyValue('--couleur-onde').trim(), morceaux: [] },
    };
    const filet = css.getPropertyValue('--filet').trim();
    let source = null, patient = null, image = 0, derniereImage = 0, reouverture = 0;
    /** Heure du tracé = performance.now() + decalage ; null tant que rien n'est reçu. */
    let decalage = null;
    let derniereReception = 0, ouvertA = 0;

    function recevoir(e) {
      const o = JSON.parse(e.data);
      const trace = traces[o.type];
      if (!trace) return;
      const brut = atob(o.v);
      const v = new Uint8Array(brut.length);
      for (let i = 0; i < brut.length; i++) v[i] = brut.charCodeAt(i);
      const m = { debut: o.debut, pas: o.pas, v, fin: o.debut + v.length * o.pas };
      const dernier = trace.morceaux.at(-1);
      // Horloge du moniteur reculée, ou reprise du flux après une reconnexion : on repart de ce qui arrive.
      if (dernier && m.debut < dernier.debut) trace.morceaux.length = 0;
      trace.morceaux.push(m);
      while (trace.morceaux[0].fin < m.fin - FENETRE_MS - 2000) trace.morceaux.shift();
      const maintenant = performance.now();
      derniereReception = maintenant;
      // La tête du tracé suit la fin du dernier morceau avec un retard d'un morceau et une marge : elle avance
      // régulièrement au lieu de sauter à chaque réception. Correction lente, sauf écart net (reprise, horloge).
      const vise = m.debut - MARGE_MS - maintenant;
      if (decalage === null || Math.abs(vise - decalage) > ECART_NET_MS) decalage = vise;
      else decalage += (vise - decalage) * 0.05;
    }

    function ouvrirFlux() {
      const s = new EventSource(`/api/ondes?patient=${encodeURIComponent(patient)}`);
      source = s;
      s.addEventListener('onde', recevoir);
      // Sur un refus (session finie, trop d'écrans), le navigateur n'essaie plus : on réessaie nous-mêmes.
      s.onerror = () => {
        if (s.readyState !== EventSource.CLOSED || source !== s) return;
        reouverture = setTimeout(ouvrirFlux, ATTENTE_REOUVERTURE_MS);
      };
    }

    function ouvrir(patientId) {
      fermer();
      patient = patientId;
      ouvertA = performance.now();
      ouvrirFlux();
      image = requestAnimationFrame(boucle);
    }

    function fermer() {
      source?.close();
      source = null;
      patient = null;
      clearTimeout(reouverture);
      cancelAnimationFrame(image);
      decalage = null;
      derniereReception = 0;
      for (const t of Object.values(traces)) t.morceaux.length = 0;
      etat.textContent = '';
    }

    function boucle(ts) {
      image = requestAnimationFrame(boucle);
      if (document.hidden || ts - derniereImage < IMAGE_MIN_MS - 2) return;
      derniereImage = ts;
      const maintenant = performance.now();
      const muet = maintenant - Math.max(derniereReception, ouvertA) > SANS_SIGNAL_MS;
      const texte = muet ? 'Aucune courbe reçue du moniteur.' : '';
      if (etat.textContent !== texte) etat.textContent = texte;
      for (const type of Object.keys(traces)) dessiner(traces[type], ECHELLES[type], decalage === null ? null : maintenant + decalage);
    }

    function dessiner(trace, echelle, tete) {
      const c = trace.canvas, dpr = window.devicePixelRatio || 1;
      const l = c.clientWidth, h = c.clientHeight;
      if (!l || !h) return;
      const pl = Math.round(l * dpr), ph = Math.round(h * dpr);
      if (c.width !== pl || c.height !== ph) { c.width = pl; c.height = ph; }
      const ctx = c.getContext('2d');
      ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
      ctx.clearRect(0, 0, l, h);
      ctx.strokeStyle = filet;
      ctx.lineWidth = 1;
      ctx.beginPath();
      for (let s = 1; s < FENETRE_MS / 1000; s++) { const x = Math.round((s * 1000 * l) / FENETRE_MS) + 0.5; ctx.moveTo(x, 0); ctx.lineTo(x, h); }
      ctx.stroke();
      if (tete === null) return;

      const Y = (v) => h - 6 - ((v - echelle.min) / (echelle.max - echelle.min)) * (h - 12);
      const debut = tete - FENETRE_MS + EFFACEMENT_MS;
      ctx.strokeStyle = trace.couleur;
      ctx.lineWidth = 1.7;
      ctx.lineJoin = 'round';
      ctx.beginPath();
      let precedent = null, xPrecedent = 0, y = 0;
      for (const m of trace.morceaux) {
        if (m.fin < debut || m.debut > tete) continue;
        for (let i = 0; i < m.v.length; i++) {
          const t = m.debut + i * m.pas;
          if (t < debut || t > tete) continue;
          const x = ((t % FENETRE_MS) / FENETRE_MS) * l;
          y = Y(m.v[i]);
          // Trou dans la courbe, ou retour au bord gauche : nouveau trait.
          if (precedent === null || t - precedent > m.pas * 2 || x < xPrecedent) ctx.moveTo(x, y); else ctx.lineTo(x, y);
          precedent = t;
          xPrecedent = x;
        }
      }
      ctx.stroke();
      if (precedent !== null && tete - precedent < 100) {
        ctx.beginPath();
        ctx.arc(xPrecedent, y, 2.5, 0, Math.PI * 2);
        ctx.fillStyle = trace.couleur;
        ctx.fill();
      }
    }

    return { ouvrir, fermer };
  }

  return { creer };
})();
