/*
 * Tableau de bord : une carte par chambre, mise à jour par SSE (/events).
 * Générique par type de paramètre : le libellé et l'unité viennent des événements,
 * une carte peut afficher plusieurs paramètres (un bloc par type).
 */
(() => {
  'use strict';

  const FENETRE_COURBE_MS = 2 * 60 * 1000;   // courbe : 2 dernières minutes
  const SILENCE_MS = 5000;                   // appareil silencieux au-delà
  const RECONNEXION_MAX_MS = 30000;
  /** Couleur de trace par type (convention des appareils de chevet) ; défaut pour les autres. */
  const COULEURS = { FREQUENCE_CARDIAQUE: '#4ade80' };
  const COULEUR_DEFAUT = '#7cc4ff';
  const COULEURS_NIVEAU = { HAUTE: '#f87171', BASSE: '#fbbf24' };

  const $ = (id) => document.getElementById(id);
  const grille = $('grille');
  const modeleCarte = $('modele-carte');
  const modeleParametre = $('modele-parametre');

  /** chambre -> { el, patientId, appareilId, derniereReception, parametres: Map(type -> etat) } */
  const chambres = new Map();
  /** id -> alerte active */
  const alertesActives = new Map();

  const heure = new Intl.DateTimeFormat('fr-FR', { hour: '2-digit', minute: '2-digit', second: '2-digit' });
  const formatNombre = (v) => (v == null ? '—' : Number.isInteger(v) ? String(v)
      : v.toLocaleString('fr-FR', { maximumFractionDigits: 1 }));

  function duree(ms) {
    const s = Math.max(0, Math.floor(ms / 1000));
    if (s < 60) return `${s} s`;
    const m = Math.floor(s / 60);
    if (m < 60) return `${m} min ${String(s % 60).padStart(2, '0')} s`;
    return `${Math.floor(m / 60)} h ${String(m % 60).padStart(2, '0')}`;
  }

  // ------------------------------------------------------------------ cartes

  function comparerChambres(a, b) {
    return a.localeCompare(b, 'fr', { numeric: true });
  }

  function carte(chambre, patientId) {
    let c = chambres.get(chambre);
    if (c) {
      if (patientId && c.patientId !== patientId) {
        c.patientId = patientId;
        c.el.querySelector('.patient').textContent = patientId;
      }
      return c;
    }
    const el = modeleCarte.content.firstElementChild.cloneNode(true);
    const idTitre = `chambre-${chambre.replace(/[^A-Za-z0-9_-]/g, '_')}`;
    el.id = `carte-${idTitre}`;
    el.tabIndex = -1;
    el.dataset.chambre = chambre;
    el.querySelector('.chambre').id = idTitre;
    el.setAttribute('aria-labelledby', idTitre);
    el.querySelector('.chambre-numero').textContent = chambre;
    el.querySelector('.patient').textContent = patientId || 'Patient inconnu';
    el.querySelector('.appareil').textContent = '—';
    c = { el, chambre, patientId, appareilId: null, derniereReception: 0, derniereMesure: null, parametres: new Map() };
    chambres.set(chambre, c);

    // Insertion triée par numéro de chambre
    const suivante = [...chambres.keys()].filter((k) => comparerChambres(k, chambre) > 0).sort(comparerChambres)[0];
    const vide = $('vide');
    if (vide) vide.remove();
    grille.insertBefore(el, suivante ? chambres.get(suivante).el : null);
    $('nb-chambres').textContent = String(chambres.size);
    return c;
  }

  function parametre(c, type, libelle, unite) {
    let p = c.parametres.get(type);
    if (p) {
      if (libelle && p.libelle !== libelle) { p.libelle = libelle; p.el.querySelector('.libelle').textContent = libelle; }
      if (unite && p.unite !== unite) { p.unite = unite; p.el.querySelector('.unite').textContent = unite; }
      return p;
    }
    const el = modeleParametre.content.firstElementChild.cloneNode(true);
    el.dataset.type = type;
    el.querySelector('.libelle').textContent = libelle || type;
    el.querySelector('.unite').textContent = unite || '';
    const canvas = el.querySelector('.courbe');
    canvas.setAttribute('aria-label', `Courbe des 2 dernières minutes : ${libelle || type}`);
    p = { el, type, libelle, unite, canvas, points: [], valeur: null, couleur: COULEURS[type] || COULEUR_DEFAUT };
    el.style.setProperty('--couleur-param', p.couleur);
    c.parametres.set(type, p);
    c.el.querySelector('.parametres').appendChild(el);
    chargerHistorique(c, p);
    return p;
  }

  /** Remplit la courbe avec les 2 dernières minutes déjà enregistrées. */
  async function chargerHistorique(c, p) {
    if (!c.patientId) return;
    try {
      const url = `/api/historique?patient=${encodeURIComponent(c.patientId)}&type=${encodeURIComponent(p.type)}&minutes=2`;
      const rep = await fetch(url, { cache: 'no-store' });
      if (!rep.ok) return;
      const mesures = await rep.json();
      const dejaLa = new Set(p.points.map((pt) => pt.t));
      const anciens = mesures.filter((m) => !dejaLa.has(m.horodatage)).map((m) => ({ t: m.horodatage, v: m.valeur }));
      p.points = anciens.concat(p.points).sort((a, b) => a.t - b.t);
      dessiner(c, p);
    } catch (e) {
      console.warn('historique indisponible', e);
    }
  }

  function recevoirMesure(m) {
    const c = carte(m.chambre, m.patientId);
    const p = parametre(c, m.type, m.libelle, m.unite);
    const maintenant = Date.now();
    c.derniereReception = maintenant;
    c.derniereMesure = m.horodatage;
    if (c.appareilId !== m.appareilId) {
      c.appareilId = m.appareilId;
      c.el.querySelector('.appareil').textContent = m.appareilId;
    }
    p.valeur = m.valeur;
    p.points.push({ t: m.horodatage, v: m.valeur });
    p.el.querySelector('.valeur').textContent = formatNombre(m.valeur);
    const time = c.el.querySelector('.derniere');
    time.textContent = heure.format(m.horodatage);
    time.dateTime = new Date(m.horodatage).toISOString();
    majEtatCarte(c);
    dessiner(c, p);
  }

  // ------------------------------------------------------------------ courbe

  function dessiner(c, p) {
    const canvas = p.canvas;
    const largeur = canvas.clientWidth;
    const hauteur = canvas.clientHeight;
    if (!largeur || !hauteur) return;
    const dpr = window.devicePixelRatio || 1;
    if (canvas.width !== Math.round(largeur * dpr) || canvas.height !== Math.round(hauteur * dpr)) {
      canvas.width = Math.round(largeur * dpr);
      canvas.height = Math.round(hauteur * dpr);
    }
    const ctx = canvas.getContext('2d');
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    ctx.clearRect(0, 0, largeur, hauteur);

    // L'axe du temps suit l'horodatage des mesures (horloge des appareils), pas celle du navigateur.
    const fin = p.points.length ? Math.max(p.points[p.points.length - 1].t, c.derniereMesure || 0) : Date.now();
    const debut = fin - FENETRE_COURBE_MS;
    p.points = p.points.filter((pt) => pt.t >= debut - 2000);
    const visibles = p.points;

    // Quadrillage discret
    ctx.strokeStyle = 'rgba(154, 169, 185, 0.10)';
    ctx.lineWidth = 1;
    ctx.beginPath();
    for (let i = 1; i < 4; i++) {
      const y = Math.round((hauteur * i) / 4) + 0.5;
      ctx.moveTo(0, y); ctx.lineTo(largeur, y);
    }
    for (let i = 1; i < 4; i++) {           // repères toutes les 30 s
      const x = Math.round((largeur * i) / 4) + 0.5;
      ctx.moveTo(x, 0); ctx.lineTo(x, hauteur);
    }
    ctx.stroke();
    if (visibles.length < 2) return;

    let min = Infinity, max = -Infinity;
    for (const pt of visibles) { if (pt.v < min) min = pt.v; if (pt.v > max) max = pt.v; }
    const marge = Math.max((max - min) * 0.15, 5);
    min -= marge; max += marge;
    const haut = 6, bas = 6;
    const x = (t) => ((t - debut) / FENETRE_COURBE_MS) * largeur;
    const y = (v) => haut + (1 - (v - min) / (max - min)) * (hauteur - haut - bas);

    const style = getComputedStyle(p.el).getPropertyValue('--couleur').trim();
    const couleur = c.el.classList.contains('silencieuse') ? '#7d8c9c' : (style.startsWith('#') ? style : p.couleur);

    // Remplissage dégradé sous la courbe
    const degrade = ctx.createLinearGradient(0, 0, 0, hauteur);
    degrade.addColorStop(0, hexAlpha(couleur, 0.22));
    degrade.addColorStop(1, hexAlpha(couleur, 0));
    ctx.beginPath();
    ctx.moveTo(x(visibles[0].t), hauteur);
    for (const pt of visibles) ctx.lineTo(x(pt.t), y(pt.v));
    ctx.lineTo(x(visibles[visibles.length - 1].t), hauteur);
    ctx.closePath();
    ctx.fillStyle = degrade;
    ctx.fill();

    ctx.beginPath();
    visibles.forEach((pt, i) => (i ? ctx.lineTo(x(pt.t), y(pt.v)) : ctx.moveTo(x(pt.t), y(pt.v))));
    ctx.strokeStyle = couleur;
    ctx.lineWidth = 1.75;
    ctx.lineJoin = 'round';
    ctx.lineCap = 'round';
    ctx.stroke();

    // Point courant
    const dernier = visibles[visibles.length - 1];
    ctx.beginPath();
    ctx.arc(x(dernier.t), y(dernier.v), 3, 0, Math.PI * 2);
    ctx.fillStyle = couleur;
    ctx.fill();
  }

  function hexAlpha(hex, alpha) {
    const n = parseInt(hex.slice(1), 16);
    return `rgba(${(n >> 16) & 255}, ${(n >> 8) & 255}, ${n & 255}, ${alpha})`;
  }

  // ------------------------------------------------------------------ alertes

  function alertesDe(c) {
    return [...alertesActives.values()].filter((a) => a.chambre === c.chambre);
  }

  function majEtatCarte(c) {
    const maintenant = Date.now();
    const silencieuse = maintenant - c.derniereReception > SILENCE_MS;
    const alertes = alertesDe(c);
    const haute = alertes.some((a) => a.niveau === 'HAUTE');
    const basse = !haute && alertes.length > 0;
    const el = c.el;
    el.classList.toggle('alerte-haute', haute);
    el.classList.toggle('alerte-basse', basse);
    el.classList.toggle('silencieuse', silencieuse);
    el.querySelector('.silence').hidden = !silencieuse;

    for (const p of c.parametres.values()) {
      const a = alertes.find((x) => x.type === p.type);
      p.el.classList.toggle('alerte-haute', !!a && a.niveau === 'HAUTE');
      p.el.classList.toggle('alerte-basse', !!a && a.niveau === 'BASSE');
    }

    let etat;
    if (haute || basse) {
      etat = alertes.length > 1 ? `${alertes.length} alertes` : haute ? 'Alerte haute' : 'Alerte basse';
    } else if (!c.derniereReception) {
      etat = 'En attente';
    } else if (silencieuse) {
      etat = 'Sans signal';
    } else {
      etat = 'Normal';
    }
    el.querySelector('.etat').textContent = etat;
  }

  function annoncer(id, texte) {
    const zone = $(id);
    zone.textContent = '';
    // Léger délai : garantit que le lecteur d'écran perçoit le changement.
    setTimeout(() => { zone.textContent = texte; }, 50);
  }

  // Ids d'alertes déjà fermées : une photo /api/alertes/actives arrivée en retard ne doit pas les rouvrir.
  const alertesFermees = new Set();
  // Alertes reçues en SSE pendant un chargement de la photo : la photo ne doit pas les effacer.
  let recuesPendantChargement = null;

  function recevoirAlerte(a, annoncerChangement) {
    if (a.fin == null && alertesFermees.has(a.id)) return;
    if (a.fin != null) alertesFermees.add(a.id);
    if (recuesPendantChargement && annoncerChangement) recuesPendantChargement.add(a.id);
    const c = carte(a.chambre, a.patientId);
    if (a.type) parametre(c, a.type, a.libelle, a.unite);
    const nom = (a.libelle || a.type || 'paramètre').toLowerCase();
    if (a.fin == null) {
      const nouvelle = !alertesActives.has(a.id);
      alertesActives.set(a.id, a);
      if (nouvelle && annoncerChangement) {
        annoncer('annonce-alerte', `Alerte ${a.niveau === 'HAUTE' ? 'haute' : 'basse'}, chambre ${a.chambre}, `
            + `${nom} ${formatNombre(a.valeurDeclenchement)} ${a.unite || ''}`);
      }
    } else if (alertesActives.delete(a.id) && annoncerChangement) {
      annoncer('annonce-info', `Fin d'alerte, chambre ${a.chambre}, ${nom}`);
    }
    majEtatCarte(c);
    for (const p of c.parametres.values()) dessiner(c, p);
    majBandeau();
  }

  function majBandeau() {
    const bandeau = $('bandeau');
    const liste = $('liste-alertes');
    const alertes = [...alertesActives.values()].sort((a, b) =>
      (a.niveau === b.niveau ? 0 : a.niveau === 'HAUTE' ? -1 : 1) || a.debut - b.debut);
    const n = alertes.length;
    $('nb-alertes').textContent = String(n);
    $('nb-alertes').classList.toggle('actif', n > 0);
    $('nb-alertes').classList.toggle('basse', n > 0 && alertes.every((a) => a.niveau !== 'HAUTE'));
    bandeau.classList.toggle('actif', n > 0);
    bandeau.classList.toggle('que-basses', n > 0 && alertes.every((a) => a.niveau !== 'HAUTE'));
    $('bandeau-titre').textContent = n === 0 ? 'Aucune alerte active'
      : n === 1 ? '1 alerte active' : `${n} alertes actives`;

    const maintenant = Date.now();
    liste.replaceChildren(...alertes.map((a) => {
      const li = document.createElement('li');
      li.className = a.niveau === 'HAUTE' ? 'haute' : 'basse';
      const bouton = document.createElement('button');
      bouton.type = 'button';
      const niveau = document.createElement('span');
      niveau.className = 'niveau';
      niveau.textContent = a.niveau === 'HAUTE' ? 'Haute' : 'Basse';
      const texte = document.createElement('span');
      texte.textContent = `Ch. ${a.chambre} · ${a.patientId} — ${a.libelle || a.type} `
          + `${formatNombre(a.valeurDeclenchement)} ${a.unite || ''}`.trimEnd();
      const depuis = document.createElement('span');
      depuis.className = 'duree';
      depuis.dataset.debut = String(a.debut);
      depuis.textContent = texteDuree(a.debut, maintenant);
      bouton.append(niveau, texte, depuis);
      bouton.addEventListener('click', () => {
        const c = chambres.get(a.chambre);
        if (c) { c.el.scrollIntoView({ behavior: 'smooth', block: 'center' }); c.el.focus({ preventScroll: true }); }
      });
      li.append(bouton);
      return li;
    }));
  }

  function texteDuree(debut, maintenant) {
    return `depuis ${heure.format(debut)} (${duree(maintenant - debut)})`;
  }

  /** Met à jour les durées sans reconstruire le bandeau (ne fait pas perdre le focus clavier). */
  function majDurees() {
    const maintenant = Date.now();
    for (const el of document.querySelectorAll('#liste-alertes .duree')) {
      el.textContent = texteDuree(Number(el.dataset.debut), maintenant);
    }
  }

  async function chargerAlertesActives() {
    recuesPendantChargement = new Set();
    try {
      const rep = await fetch('/api/alertes/actives', { cache: 'no-store' });
      if (!rep.ok) return;
      const liste = await rep.json();
      // Resynchronisation complète (utile après une reconnexion : des fins ont pu être manquées),
      // sans toucher aux alertes reçues en temps réel pendant le chargement, plus récentes que la photo.
      const ids = new Set(liste.map((a) => a.id));
      for (const id of [...alertesActives.keys()]) {
        if (!ids.has(id) && !recuesPendantChargement.has(id)) alertesActives.delete(id);
      }
      for (const a of liste) recevoirAlerte(a, false);
      for (const c of chambres.values()) majEtatCarte(c);
      majBandeau();
    } catch (e) {
      console.warn('alertes actives indisponibles', e);
    } finally {
      recuesPendantChargement = null;
    }
  }

  // ------------------------------------------------------------------ connexion SSE

  let source = null;
  let delaiReconnexion = 1000;
  let minuterieReconnexion = null;

  function etatConnexion(classe, texte) {
    const el = $('connexion');
    el.className = `connexion ${classe}`;
    el.querySelector('.texte').textContent = texte;
  }

  function connecter() {
    clearTimeout(minuterieReconnexion);
    if (source) source.close();
    etatConnexion('attente', 'Connexion…');
    source = new EventSource('/events');
    source.addEventListener('open', () => {
      delaiReconnexion = 1000;
      etatConnexion('ok', 'Temps réel');
      chargerAlertesActives();
    });
    source.addEventListener('mesure', (e) => lire(e, recevoirMesure));
    source.addEventListener('alerte', (e) => lire(e, (a) => recevoirAlerte(a, true)));
    source.addEventListener('error', () => {
      if (source.readyState === EventSource.CLOSED) {
        // Le navigateur a abandonné : on reprend la main avec un délai croissant.
        etatConnexion('perdue', 'Connexion perdue');
        minuterieReconnexion = setTimeout(connecter, delaiReconnexion);
        delaiReconnexion = Math.min(delaiReconnexion * 2, RECONNEXION_MAX_MS);
      } else {
        etatConnexion('attente', 'Reconnexion…');
      }
    });
  }

  function lire(evenement, traiter) {
    try {
      traiter(JSON.parse(evenement.data));
    } catch (e) {
      console.warn('événement illisible', evenement.data, e);
    }
  }

  // ------------------------------------------------------------------ horloge

  function tic() {
    $('horloge').textContent = heure.format(Date.now());
    for (const c of chambres.values()) {
      majEtatCarte(c);
      for (const p of c.parametres.values()) dessiner(c, p);
    }
    majDurees();
  }

  window.addEventListener('resize', () => {
    for (const c of chambres.values()) for (const p of c.parametres.values()) dessiner(c, p);
  });

  tic();
  setInterval(tic, 1000);
  chargerAlertesActives();
  connecter();
})();
