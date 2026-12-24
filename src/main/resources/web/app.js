/*
 * MedMon · tableau de bord du poste de surveillance (HTML + JS vanilla, sans dépendance).
 *
 * Données :
 *   - /events (SSE)            : événements « mesure », « mesures » (lot) et « alerte » en temps réel ;
 *   - /api/seuils/service      : seuils de tout le service, réglables par un médecin (« /regler », « /effet ») ;
 *   - /api/alertes/recentes    : alertes des dernières 24 h (journal, resynchronisation) ;
 *   - /api/liaison             : mesures reçues et perdues par le moniteur d'un patient (vue détail) ;
 *   - /api/historique          : mesures d'un patient (courbes, vue détail) ;
 *   - /api/sejours             : patients hospitalisés (identité, motif, seuils adaptés à leur pathologie),
 *                                tenus à jour par les événements « sejour » (admission) et « sortie » ;
 *   - /api/acquittements       : alertes déjà prises en compte (partagé entre tous les écrans, événement « acquittement ») ;
 *   - /api/escalades           : alertes restées sans réponse (événement « escalade ») : rappel, puis appel du médecin ;
 *   - /api/tendance            : résumés (min, max, moyenne) pour les courbes longues de la vue détail ;
 *   - /api/session             : soignant connecté, son rôle et ses droits ;
 *   - /api/lits/refus, /api/moniteurs : lits à vérifier (événement « lits ») et état des moniteurs (moniteurs.js) ;
 *   - /api/seuils/patient      : réglage des seuils d'un patient (médecin) ; tous les écrans le reçoivent par « sejour ».
 *   - /api/ondes               : courbes ECG et pouls du patient dont le dossier est ouvert ;
 *   - /api/export/bilan        : bilan du séjour en PDF (médecin).
 * L'alarme sonore est dans alarme.js, les courbes en direct dans ondes.js.
 * Tout est générique par type de paramètre : libellé et unité viennent des événements.
 */
(() => {
  'use strict';

  // ------------------------------------------------------------------ réglages
  const FENETRE_CARTE_MS = 60 * 1000;        // courbe des cartes : dernière minute
  const SILENCE_MS = 5000;                   // appareil silencieux au-delà
  const IMAGE_MIN_MS = 1000 / 30;            // rendu continu plafonné à 30 images/s
  const RETARD_MIN_MS = 100, RETARD_MAX_MS = 2000;  // retard de la courbe = intervalle estimé, borné
  const RECONNEXION_MAX_MS = 30000;
  const SEAU_DEBIT_MS = 10000;               // débit de mesures : seaux de 10 s
  const NB_SEAUX_DEBIT = 30;                 // sur 5 minutes

  const css = getComputedStyle(document.documentElement);
  const couleur = (nom) => css.getPropertyValue(nom).trim();
  const C = {
    vital: couleur('--vital'), critique: couleur('--critique'), avertissement: couleur('--avertissement'), signal: couleur('--signal'),
    silence: couleur('--silence'), filet: couleur('--filet'), texte3: couleur('--texte-3'),
  };
  /**
   * Présentation de chaque paramètre, sur le modèle des moniteurs de chevet : couleur de trace conventionnelle
   * (FC verte, SpO2 cyan, respiration jaune, température violette), décimales, et place dans la carte.
   * courbe : tracé de la dernière minute (paramètres continus) ; sinon une case chiffrée compacte.
   * La couleur dit de quel paramètre il s'agit et ne change jamais ; c'est le cadre qui dit la gravité (ADR 0026).
   * La diastolique s'affiche dans la case de la systolique (« PA 120/78 »).
   */
  const PARAMETRES = {
    FREQUENCE_CARDIAQUE: { abr: 'FC', nom: 'Fréq. cardiaque', couleur: C.vital, dec: 0, ordre: 1, courbe: true },
    SATURATION_OXYGENE: { abr: 'SpO₂', nom: 'Saturation', couleur: '#3cc8f0', dec: 0, ordre: 2, courbe: true },
    PRESSION_SYSTOLIQUE: { abr: 'PA', nom: 'PA systolique', couleur: '#ff6b70', dec: 0, ordre: 3 },
    PRESSION_DIASTOLIQUE: { abr: 'PAD', nom: 'PA diastolique', couleur: '#ff6b70', dec: 0, ordre: 4, dansSystolique: true },
    FREQUENCE_RESPIRATOIRE: { abr: 'FR', nom: 'Respiration', couleur: '#f5d547', dec: 0, ordre: 5 },
    TEMPERATURE: { abr: 'T°', couleur: '#d7a6ff', dec: 1, ordre: 6 },
  };
  const infoType = (type) => PARAMETRES[type] || { abr: null, couleur: '#6aa9ff', dec: 1, ordre: 99 };
  const couleurType = (type) => infoType(type).couleur;

  const $ = (id) => document.getElementById(id);

  const alarme = window.MedmonAlarme.creer({ bouton: $('son'), annoncer: (t) => annoncer('annonce-info', t) });

  const ondes = window.MedmonOndes.creer({ ecg: $('onde-ecg'), pouls: $('onde-pouls') });

  // ------------------------------------------------------------------ état
  /** chambre -> { chambre, patientId, appareilId, el, derniere, parametres: Map(type -> p) } */
  const chambres = new Map();
  /** id -> alerte (actives et terminées, 24 h) */
  const alertes = new Map();
  /** Ids d'alertes fermées : une photo serveur arrivée en retard ne doit pas les rouvrir. */
  const fermees = new Set();
  /** Alertes reçues en direct pendant un chargement de la photo serveur. */
  let recuesPendantChargement = null;
  /** id d'alerte -> { par, a } : acquittements enregistrés par le serveur, identiques sur tous les écrans. */
  const acquittees = new Map();
  /** clé d'alerte -> { niveau, a } : alertes sans réponse (1 : rappel, 2 : médecin appelé), décidé par le serveur. */
  const escalades = new Map();
  const ESCALADE_MEDECIN = 2;
  /** Soignant connecté : { identifiant, role, droits }. */
  let session = {};
  let seuils = {};
  /** patientId (IPP) -> séjour en cours : identité, motif, seuils propres au patient. */
  const sejours = new Map();
  /** Seuil d'un paramètre pour un patient : le sien (pathologie), sinon celui par défaut. */
  /** « DUPONT J. (IPP) » pour les listes ; l'IPP seul si le patient est sorti ou inconnu. */
  /** Noms déjà vus : un patient sorti garde son nom dans le journal des alertes. */
  const nomsConnus = new Map();
  const nomCourt = (patientId) => {
    const s = sejours.get(patientId);
    if (s) nomsConnus.set(patientId, `${s.nom.toLocaleUpperCase('fr-FR')} ${s.prenom.charAt(0)}. (${patientId})`);
    return nomsConnus.get(patientId) || `IPP ${patientId}`;
  };
  const seuilDe = (patientId, type) => sejours.get(patientId)?.seuils?.[type] || seuils[type];
  const debit = { seaux: new Array(NB_SEAUX_DEBIT).fill(0), seauCourant: Math.floor(Date.now() / SEAU_DEBIT_MS) };
  let filtre = 'toutes';
  // ------------------------------------------------------------------ services (ADR 0037)
  /** Services connus de l'écran, dans l'ordre d'affichage ; un code inconnu s'affiche tel quel, après les autres. */
  const SERVICES = { REA: { nom: 'Réanimation', court: 'Réa' }, USC: { nom: 'USC', court: 'USC' } };
  const CLE_SERVICE = 'medmon.service';
  /** chambre -> code du service : reste connu quand le patient est sorti, pour le journal des alertes. */
  const serviceDeChambre = new Map();
  /** Service affiché, gardé par ce navigateur ; null : tous. */
  let serviceChoisi = localStorage.getItem(CLE_SERVICE);
  const nomService = (code) => SERVICES[code]?.nom || code || '';
  const serviceCourt = (code) => SERVICES[code]?.court || code || '';
  /** Codes des services vus, triés. Gardés en liste : chaque carte demande s'il y en a plusieurs. */
  let services = [];
  const rangService = (code) => { const i = Object.keys(SERVICES).indexOf(code); return i < 0 ? 99 : i; };
  const plusieursServices = () => services.length > 1;
  /** Une chambre dont le service est inconnu (patient non identifié) s'affiche toujours : on ne cache pas un doute. */
  const dansService = (code) => !serviceChoisi || !plusieursServices() || !code || code === serviceChoisi;
  const chambreAffichee = (chambre) => dansService(serviceDeChambre.get(chambre));
  /** « Réa ch. 115 », ou « Ch. 115 » si le poste ne surveille qu'un service. */
  function lieu(chambre) {
    const s = plusieursServices() && serviceDeChambre.get(chambre);
    return s ? `${serviceCourt(s)} ch. ${chambre}` : `Ch. ${chambre}`;
  }

  /** Retient le service d'une chambre ; reconstruit les boutons si un service apparaît. */
  function noterService(chambre, code) {
    if (!chambre || !code || serviceDeChambre.get(chambre) === code) return;
    serviceDeChambre.set(chambre, code);
    if (!services.includes(code)) {
      services = [...services, code].sort((a, b) => rangService(a) - rangService(b) || comparerChambres(a, b));
      construireServices();
    }
    const c = chambres.get(chambre);
    if (c) { majIdentite(c); appliquerFiltre(c); }
  }

  function construireServices() {
    const connus = services;
    const zone = $('filtres-service');
    zone.hidden = connus.length < 2 || vue === 'seuils-service';
    const tous = connus.length === 2 ? 'Les deux services' : 'Tous les services';
    zone.replaceChildren(...[[null, tous, connus.length === 2 ? 'Les deux' : 'Tous'], ...connus.map((s) => [s, nomService(s), serviceCourt(s)])].map(([code, nom, court]) => {
      const b = document.createElement('button');
      b.type = 'button';
      b.dataset.service = code || '';
      b.title = nom;
      for (const [classe, texte] of [['large', nom], ['etroit', court]]) b.append(Object.assign(document.createElement('span'), { className: classe, textContent: texte }));
      b.addEventListener('click', () => changerService(code));
      return b;
    }));
    marquerService();
    for (const c of chambres.values()) { majIdentite(c); appliquerFiltre(c); }
    majSeuilsService();
  }

  function marquerService() {
    for (const b of $('filtres-service').children) b.setAttribute('aria-pressed', String((b.dataset.service || null) === serviceChoisi));
  }

  /**
   * Le choix porte sur les patients, le journal, les sortis et les moniteurs. Les alertes en cours (barre, bandeau, badge,
   * son) restent celles de tous les services : un filtre oublié ne doit pas cacher une alarme.
   */
  function changerService(code) {
    serviceChoisi = code;
    if (code) localStorage.setItem(CLE_SERVICE, code); else localStorage.removeItem(CLE_SERVICE);
    marquerService();
    changerFiltre(filtre);
    majAlertesGlobales();
    chercherSortis();
    MedmonMoniteurs.afficher();
  }
  let vue = 'ensemble';
  let filtreJournal = 'toutes';
  const detail = { chambre: null, type: null, minutes: 10, series: new Map(), retourFocus: null };

  // ------------------------------------------------------------------ formats
  const fmtHeure = new Intl.DateTimeFormat('fr-FR', { hour: '2-digit', minute: '2-digit', second: '2-digit' });
  const fmtHeureCourte = new Intl.DateTimeFormat('fr-FR', { hour: '2-digit', minute: '2-digit' });
  const fmtJour = new Intl.DateTimeFormat('fr-FR', { day: '2-digit', month: '2-digit', year: 'numeric', timeZone: 'UTC' });
  const fmtDateHeure = new Intl.DateTimeFormat('fr-FR', { day: 'numeric', month: 'short', hour: '2-digit', minute: '2-digit' });
  const fmtJourHeure = new Intl.DateTimeFormat('fr-FR', { weekday: 'short', hour: '2-digit', minute: '2-digit' });
  const instantMs = (v) => (typeof v === 'number' ? v : Date.parse(v));
  const fmtDate = new Intl.DateTimeFormat('fr-FR', { weekday: 'short', day: 'numeric', month: 'short' });
  // Formateurs créés une fois : toLocaleString à chaque appel coûte cher à des milliers de mesures/s.
  const formatsNombre = [0, 1, 2].map((d) => new Intl.NumberFormat('fr-FR', { minimumFractionDigits: d, maximumFractionDigits: d }));
  const nombre = (v, dec = 0) => (v == null || Number.isNaN(v) ? '—' : formatsNombre[dec].format(v));
  const valeurAffichee = (v, type) => nombre(v, infoType(type).dec);

  function duree(ms) {
    const s = Math.max(0, Math.floor(ms / 1000));
    if (s < 60) return `${s} s`;
    const m = Math.floor(s / 60);
    if (m < 60) return `${m} min ${String(s % 60).padStart(2, '0')}`;
    return `${Math.floor(m / 60)} h ${String(m % 60).padStart(2, '0')}`;
  }
  // Un seul comparateur créé une fois : localeCompare(…, options) en recrée un à chaque appel, et le tri des
  // chambres à chaque nouvelle carte coûtait 330 ms de calcul au chargement de 170 patients (P-04).
  const comparerChambres = new Intl.Collator('fr', { numeric: true }).compare;

  // ------------------------------------------------------------------ alertes : requêtes d'état
  const estActive = (a) => a.fin == null;
  /*
   * Index des alertes actives par patient, reconstruit seulement quand les alertes changent :
   * les cartes le consultent à chaque image, un balayage de toutes les alertes coûterait trop cher
   * avec des centaines de patients.
   */
  let indexActives = null;
  const invaliderActives = () => { indexActives = null; };
  const AUCUNE = [];
  function activesDe(patientId) {
    if (!indexActives) {
      indexActives = new Map();
      for (const a of alertes.values()) {
        if (!estActive(a)) continue;
        if (!indexActives.has(a.patientId)) indexActives.set(a.patientId, []);
        indexActives.get(a.patientId).push(a);
      }
    }
    return indexActives.get(patientId) || AUCUNE;
  }
  const activeDe = (patientId, type) => activesDe(patientId).find((a) => a.type === type);
  const toutesActives = () => [...alertes.values()].filter(estActive).sort((a, b) => a.debut - b.debut);

  /**
   * Une alerte est affichée avant d'être écrite en base (ADR 0033) : elle arrive d'abord sans id, puis une seconde fois
   * avec, quelques millisecondes plus tard (davantage si la base est en panne). D'ici là, elle porte une clé provisoire.
   * La gravité en fait partie : une alerte aggravée garde le début de l'avertissement qu'elle remplace.
   */
  const cleProvisoire = (a) => `p:${a.patientId}|${a.type}|${a.niveau}|${a.gravite}|${a.debut}`;
  const cleAlerte = (a) => (a.id == null ? cleProvisoire(a) : a.id);
  /** clé provisoire -> id : alertes dont le numéro est connu. */
  const numeros = new Map();
  /** Clés provisoires des alertes acquittées avant d'avoir un numéro : envoyées au serveur dès qu'il arrive. */
  const aAcquitter = new Set();
  const acquittementDemande = (a) => a.id == null && aAcquitter.has(cleProvisoire(a));

  const estClinique = (a) => a.niveau === 'HAUTE' || a.niveau === 'BASSE';
  /** Libellé d'une alerte : « Critique · haute », « Basse », « Signal perdu »... */
  function libelleNiveau(a) {
    if (a.niveau === 'SIGNAL_PERDU') return 'Signal perdu';
    const n = a.niveau === 'HAUTE' ? 'haute' : 'basse';
    return a.gravite === 'CRITIQUE' ? `Critique · ${n}` : n.replace(/^./, (x) => x.toUpperCase());
  }
  const classesAlerte = (a) => `${a.niveau}${a.gravite === 'CRITIQUE' && estClinique(a) ? ' CRITIQUE' : ''}`;
  /** Niveau d'escalade d'une alerte en cours : 0 si elle est acquittée ou terminée. */
  const niveauEscalade = (a) => (estActive(a) && !acquittees.has(a.id) ? escalades.get(cleAlerte(a))?.niveau || 0 : 0);
  const estCritique = (a) => estClinique(a) && a.gravite === 'CRITIQUE';
  /** Marque de gravité doublant la couleur (daltonisme) : trois, deux ou un point d'exclamation. */
  const marqueGravite = (a) => (estCritique(a) ? '!!!' : estClinique(a) ? '!!' : '!');
  /** Ordre du bandeau : médecin appelé, critiques, rappels, avertissements, signaux perdus, puis les acquittées. */
  function rang(a) {
    if (acquittees.has(a.id)) return 5;
    const e = niveauEscalade(a);
    return e === ESCALADE_MEDECIN ? 0 : estCritique(a) ? 1 : e ? 2 : estClinique(a) ? 3 : 4;
  }
  const texteAcquittement = (id) => {
    const q = acquittees.get(id);
    return q ? `acquittée par ${q.par} à ${fmtHeureCourte.format(q.a)}` : '';
  };

  // ------------------------------------------------------------------ canvas
  /*
   * Taille des canvas suivie par ResizeObserver : lire getBoundingClientRect à chaque image forcerait
   * le navigateur à recalculer la mise en page de toute la grille (mesuré : 40 % du temps à 1000 cartes).
   */
  const tailles = new WeakMap();
  const observateurTaille = 'ResizeObserver' in window ? new ResizeObserver((entrees) => {
    for (const e of entrees) {
      tailles.set(e.target, { width: e.contentRect.width, height: e.contentRect.height });
      if (e.target.id === 'detail-canvas') planifierRedessin('detail');
    }
  }) : null;
  function preparer(canvas) {
    let r = tailles.get(canvas);
    if (!r && observateurTaille) {
      // Taille inconnue : l'observateur la donnera avant le prochain affichage, on dessinera alors.
      // (getBoundingClientRect ici, pour 1000 cartes créées d'un coup, coûtait une mise en page complète chacune.)
      tailles.set(canvas, r = { width: 0, height: 0 });
      observateurTaille.observe(canvas);
    } else if (!r) {
      r = canvas.getBoundingClientRect();
    }
    const dpr = window.devicePixelRatio || 1;
    const w = Math.max(1, Math.round(r.width * dpr)), h = Math.max(1, Math.round(r.height * dpr));
    if (canvas.width !== w || canvas.height !== h) { canvas.width = w; canvas.height = h; }
    const ctx = canvas.getContext('2d');
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    ctx.clearRect(0, 0, r.width, r.height);
    return { ctx, w: r.width, h: r.height };
  }

  function alpha(hex, a) {
    const n = parseInt(hex.replace('#', ''), 16);
    return `rgba(${(n >> 16) & 255}, ${(n >> 8) & 255}, ${n & 255}, ${a})`;
  }

  /** Bornes verticales : la plage normale reste visible, les valeurs ne sortent jamais du cadre. */
  function bornesY(type, valeurs, s = seuils[type]) {
    // Marges proportionnelles à la plage : 15 bpm conviennent à la FC, pas à la température (36–38 °C).
    const marge = s ? Math.max((s.max - s.min) * 0.4, 1) : 5;
    let lo = s ? s.min - marge : Infinity, hi = s ? s.max + marge : -Infinity;
    for (const v of valeurs) { if (v < lo) lo = v - marge / 3; if (v > hi) hi = v + marge / 3; }
    if (!Number.isFinite(lo)) { lo = 0; hi = 1; }
    return { lo, hi };
  }

  /**
   * Trace une série temporelle façon moniteur : seuils en pointillés, courbe,
   * point sur la dernière valeur. Utilisé par les cartes et par la vue détail.
   */
  function tracerSerie(canvas, { type, points, debut, fin, couleurLigne, periodesAlerte = [], axes = false, tRendu = null,
                                 seuil = seuils[type], bande = false }) {
    const { ctx, w, h } = preparer(canvas);
    if (w < 10 || h < 10) return;   // pas encore mis en page
    const marge = axes ? { g: 34, d: 8, h: 8, b: 22 } : { g: 2, d: 6, h: 6, b: 6 };
    const lw = w - marge.g - marge.d, lh = h - marge.h - marge.b;
    const { lo, hi } = bornesY(type, bande ? points.flatMap((p) => [p.min ?? p.v, p.max ?? p.v]) : points.map((p) => p.v), seuil);
    const X = (t) => marge.g + ((t - debut) / (fin - debut)) * lw;
    const Y = (v) => marge.h + (1 - (v - lo) / (hi - lo)) * lh;

    // Périodes en alerte (vue détail).
    for (const p of periodesAlerte) {
      const x0 = Math.max(marge.g, X(p.debut)), x1 = Math.min(marge.g + lw, X(p.fin ?? fin));
      if (x1 <= x0) continue;
      ctx.fillStyle = alpha(estCritique(p) ? C.critique : estClinique(p) ? C.avertissement : C.signal, 0.18);
      ctx.fillRect(x0, marge.h, x1 - x0, lh);
    }

    // Plage normale (celle du patient).
    const s = seuil;
    if (s) {
      const y0 = Y(s.max), y1 = Y(s.min);
      ctx.fillStyle = alpha(C.texte3, 0.09);
      ctx.fillRect(marge.g, y0, lw, y1 - y0);
      ctx.setLineDash([3, 4]);
      ctx.strokeStyle = alpha(C.texte3, 0.45);
      ctx.lineWidth = 1;
      for (const y of [y0, y1]) { ctx.beginPath(); ctx.moveTo(marge.g, y); ctx.lineTo(marge.g + lw, y); ctx.stroke(); }
      ctx.setLineDash([]);
    }

    // Axes (vue détail).
    if (axes) {
      ctx.fillStyle = C.texte3;
      ctx.font = `11px ${couleur('--police-chiffres')}`;
      ctx.textAlign = 'right'; ctx.textBaseline = 'middle';
      // Pas des graduations : 4 à 6 lignes quelle que soit l'échelle du paramètre.
      const pas = [0.5, 1, 2, 5, 10, 20, 40, 50, 100].find((x) => (hi - lo) / x <= 6) || 100;
      ctx.strokeStyle = C.filet; ctx.lineWidth = 1;
      for (let v = Math.ceil(lo / pas) * pas; v <= hi; v += pas) {
        ctx.fillText(nombre(v, pas < 1 ? 1 : 0), marge.g - 6, Y(v));
        ctx.beginPath(); ctx.moveTo(marge.g, Y(v)); ctx.lineTo(marge.g + lw, Y(v)); ctx.stroke();
      }
      ctx.textAlign = 'center'; ctx.textBaseline = 'top';
      const nbTicks = 5;
      for (let i = 0; i <= nbTicks; i++) {
        const t = debut + ((fin - debut) * i) / nbTicks;
        ctx.textAlign = i === 0 ? 'left' : i === nbTicks ? 'right' : 'center';
        ctx.fillText((fin - debut < 10 * 60000 ? fmtHeure : fin - debut > 36 * 3600e3 ? fmtJourHeure : fmtHeureCourte).format(t), X(t), marge.h + lh + 6);
      }
    }

    const visibles = pointsVisibles(points, debut, fin, tRendu);
    if (visibles.length === 0) return;
    // La courbe entre par le bord gauche (point juste avant « debut ») : on la coupe à la zone de tracé.
    ctx.save();
    ctx.beginPath();
    ctx.rect(marge.g, 0, lw, h);
    ctx.clip();

    // Bande minimum–maximum : une chute brève reste visible, la moyenne seule l'effacerait.
    if (bande) {
      ctx.beginPath();
      visibles.forEach((p, i) => (i ? ctx.lineTo(X(p.t), Y(p.max ?? p.v)) : ctx.moveTo(X(p.t), Y(p.max ?? p.v))));
      for (let i = visibles.length - 1; i >= 0; i--) ctx.lineTo(X(visibles[i].t), Y(visibles[i].min ?? visibles[i].v));
      ctx.closePath();
      ctx.fillStyle = alpha(couleurLigne, 0.22);
      ctx.fill();
    }

    ctx.beginPath();
    visibles.forEach((p, i) => (i ? ctx.lineTo(X(p.t), Y(p.v)) : ctx.moveTo(X(p.t), Y(p.v))));
    ctx.strokeStyle = couleurLigne;
    ctx.lineWidth = axes ? 1.8 : 1.6;
    ctx.lineJoin = 'round';
    ctx.stroke();

    // Dernière valeur.
    const d = visibles.at(-1);
    ctx.beginPath();
    ctx.arc(X(d.t), Y(d.v), 3, 0, Math.PI * 2);
    ctx.fillStyle = couleurLigne;
    ctx.fill();
    ctx.restore();
  }

  /**
   * Points à tracer sur [debut, fin]. Avec tRendu (rendu continu), on garde le dernier point
   * avant « debut » pour que la courbe sorte proprement à gauche, et on termine par un point
   * interpolé exactement à tRendu : la tête de la courbe avance alors à chaque image au lieu
   * de sauter d'une mesure à l'autre.
   */
  function pointsVisibles(points, debut, fin, tRendu) {
    if (tRendu == null) return points.filter((p) => p.t >= debut && p.t <= fin);
    const res = [];
    let avant = null;
    for (const p of points) {
      if (p.t < debut) { avant = p; continue; }
      if (p.t <= tRendu) { if (!res.length && avant) res.push(avant); res.push(p); continue; }
      // Premier point après tRendu : on interpole entre le précédent et lui.
      const prec = res.at(-1) || avant;
      if (prec) {
        if (!res.length) res.push(prec);
        const k = (tRendu - prec.t) / (p.t - prec.t);
        res.push({ t: tRendu, v: prec.v + (p.v - prec.v) * k });
      }
      break;
    }
    return res;
  }

  function sparkline(canvas, valeurs) {
    const { ctx, w, h } = preparer(canvas);
    const max = Math.max(1, ...valeurs);
    const pas = w / (valeurs.length - 1);
    ctx.beginPath();
    valeurs.forEach((v, i) => {
      const x = i * pas, y = h - 2 - (v / max) * (h - 6);
      i ? ctx.lineTo(x, y) : ctx.moveTo(x, y);
    });
    ctx.strokeStyle = alpha(C.vital, 0.85);
    ctx.lineWidth = 1.4;
    ctx.stroke();
    ctx.lineTo(w, h); ctx.lineTo(0, h); ctx.closePath();
    ctx.fillStyle = alpha(C.vital, 0.08);
    ctx.fill();
  }

  // ------------------------------------------------------------------ rendu continu
  /*
   * Les événements SSE ne font que mettre à jour l'état (points, dernière valeur, carte « sale »).
   * Une seule boucle requestAnimationFrame, plafonnée à 30 images/s et en pause quand l'onglet est
   * caché, applique les changements au DOM et redessine uniquement les cartes visibles à l'écran.
   * Le coût de la page dépend donc du nombre de cartes affichées, pas du débit de mesures :
   * 1 000 patients à 4 Hz (4 000 événements/s) ne déclenchent pas 4 000 redessins par seconde.
   */
  const cartesSales = new Set();
  const cartesALecran = new Set();
  const observateur = 'IntersectionObserver' in window ? new IntersectionObserver((entrees) => {
    for (const e of entrees) {
      const c = chambres.get(e.target.dataset.chambre);
      if (!c) continue;
      if (e.isIntersecting) cartesALecran.add(c); else cartesALecran.delete(c);
    }
  }, { rootMargin: '100px' }) : null;
  let derniereImage = 0, derniereMajGlobale = 0;
  const statsRendu = { images: 0, msDessin: 0, mesures: 0 };   // lu par le parcours de test (window.medmonRendu)
  window.medmonRendu = statsRendu;

  function boucleRendu(ts) {
    requestAnimationFrame(boucleRendu);
    if (document.hidden || ts - derniereImage < IMAGE_MIN_MS - 2) return;
    derniereImage = ts;
    const t0 = performance.now();
    // Bandeau, indicateurs et journal : au plus 4 fois par seconde (à 1000 patients les alertes
    // changent sans arrêt, reconstruire la liste à chaque image coûtait une mise en page à chaque fois).
    if (alertesSales && ts - derniereMajGlobale >= 250) { derniereMajGlobale = ts; appliquerAlertesGlobales(); }
    // Seules les cartes visibles reçoivent leurs nouveaux chiffres ; les autres attendent d'apparaître.
    for (const c of cartesSales) {
      if (observateur && !cartesALecran.has(c) && detail.chambre !== c.chambre) continue;
      appliquerCarte(c);
      cartesSales.delete(c);
    }
    if (vue === 'ensemble') {
      const maintenant = Date.now();
      for (const c of (observateur ? cartesALecran : chambres.values())) {
        if (c.el.hidden) continue;
        for (const p of c.parametres.values()) dessinerParametreCarte(c, p, maintenant);
      }
    }
    // Détail : rendu continu sur les fenêtres courtes ; au-delà de 10 min un pixel vaut plusieurs
    // secondes, le redessin à chaque mesure (planifierRedessin) suffit.
    if (detail.chambre && detail.minutes <= 10) dessinerDetail(false);
    statsRendu.images++;
    statsRendu.msDessin += performance.now() - t0;
  }

  /** Applique au DOM l'état d'une carte modifiée par des mesures depuis la dernière image. */
  function appliquerCarte(c) {
    for (const p of c.parametres.values()) {
      if (p.points.length) p.valeurEl.textContent = texteValeur(c, p);
    }
    if (c.derniereHorodatage) c.el.querySelector('.derniere').textContent = fmtHeure.format(c.derniereHorodatage);
    majEtatCarte(c);
    if (detail.chambre === c.chambre) majValeursDetail();
  }

  // ------------------------------------------------------------------ redessins groupés (détail)
  const aRedessiner = new Set();
  let redessinPrevu = false;
  function planifierRedessin(cle) {
    aRedessiner.add(cle);
    if (!redessinPrevu) {
      redessinPrevu = true;
      requestAnimationFrame(() => {
        redessinPrevu = false;
        for (const k of aRedessiner) {
          if (k === 'detail') dessinerDetail(true);
          else { const c = chambres.get(k); if (c) for (const p of c.parametres.values()) dessinerParametreCarte(c, p); }
        }
        aRedessiner.clear();
      });
    }
  }

  // ------------------------------------------------------------------ cartes
  /**
   * Identité affichée sur la carte : « DUPONT Jeanne », « 72 ans · Exacerbation de BPCO ». Comme sur un bracelet,
   * le nom ne va jamais sans la date de naissance et l'IPP (infobulle) : deux patients peuvent porter le même nom.
   * Sans séjour connu (admission pas encore reçue), le patient est « non identifié » mais surveillé.
   */
  function majIdentite(c) {
    const s = sejours.get(c.patientId);
    const nom = c.el.querySelector('.patient'), sous = c.el.querySelector('.appareil');
    if (s) {
      nom.textContent = `${s.nom.toLocaleUpperCase('fr-FR')} ${s.prenom}`;
      sous.textContent = `${s.age} ans · ${s.sexe} · ${s.motif}`;
      c.el.title = `IPP ${s.patientId} · né${s.sexe === 'F' ? 'e' : ''} le ${fmtJour.format(new Date(s.naissance))} · appareil ${c.appareilId || s.appareilId || '—'}`;
    } else {
      nom.textContent = 'Patient non identifié';
      sous.textContent = `IPP ${c.patientId || '—'} · ${c.appareilId || ''}`;
      c.el.title = 'Aucune admission reçue du SIH pour ce patient : surveillé avec les seuils par défaut';
    }
    c.el.classList.toggle('non-identifie', !s);
    const service = plusieursServices() ? serviceDeChambre.get(c.chambre) : null;
    c.el.querySelector('.carte-service').textContent = serviceCourt(service);
    c.el.setAttribute('aria-label', `${service ? nomService(service) + ', ' : ''}Chambre ${c.chambre}, ${nom.textContent}, ouvrir le détail`);
  }

  function carte(chambre, patientId, appareilId) {
    let c = chambres.get(chambre);
    if (c) {
      let change = false;
      if (patientId && c.patientId !== patientId) {
        // Nouveau patient dans le lit : les courbes de l'ancien ne le concernent pas.
        c.patientId = patientId;
        for (const p of c.parametres.values()) { p.points = []; majPlage(p); }
        c.signature = null;
        change = true;
      }
      if (appareilId && c.appareilId !== appareilId) { c.appareilId = appareilId; change = true; }
      if (change) majIdentite(c);
      return c;
    }
    const el = $('modele-carte').content.firstElementChild.cloneNode(true);
    el.dataset.chambre = chambre;
    el.querySelector('.chambre-numero').textContent = chambre;

    el.addEventListener('click', () => ouvrirDetail(chambre));
    el.addEventListener('keydown', (e) => {
      if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); ouvrirDetail(chambre); }
    });
    // derniere : réception de la dernière mesure ; historiqueCharge : on sait si l'appareil a parlé récemment.
    c = { chambre, patientId, appareilId, el, derniere: 0, historiqueCharge: false, parametres: new Map() };
    chambres.set(chambre, c);
    majIdentite(c);

    // Insertion triée par numéro de chambre.
    const grille = $('grille');
    let suivante = null;   // plus petite chambre après celle-ci : un parcours, sans tri
    for (const k of chambres.keys()) {
      if (k !== chambre && comparerChambres(k, chambre) > 0 && (suivante == null || comparerChambres(k, suivante) < 0)) suivante = k;
    }
    grille.insertBefore(el, suivante ? chambres.get(suivante).el : null);
    observateur?.observe(el);
    $('vide').hidden = true;
    return c;
  }

  /** Chiffre affiché : « 120/78 » pour la tension (systolique et diastolique du même brassard). */
  function texteValeur(c, p) {
    const v = valeurAffichee(p.points.at(-1).v, p.type);
    if (p.type !== 'PRESSION_SYSTOLIQUE') return v;
    const d = c.parametres.get('PRESSION_DIASTOLIQUE');
    return d?.points.length ? `${v}/${valeurAffichee(d.points.at(-1).v, d.type)}` : v;
  }

  function parametre(c, type, libelle, unite) {
    let p = c.parametres.get(type);
    if (p) return p;
    const info = infoType(type);
    const el = $('modele-parametre').content.firstElementChild.cloneNode(true);
    el.dataset.ordre = info.ordre;
    el.style.setProperty('--couleur-param', info.couleur);   // CSSOM : permis par la CSP (style-src 'self')
    el.querySelector('.libelle').textContent = abreviation(type, libelle);
    el.querySelector('.unite').textContent = unite || '';
    el.querySelector('.trace').setAttribute('aria-label', `Courbe ${libelle || type} de la dernière minute`);
    // Paramètres continus : courbe ; paramètres ponctuels : case compacte sur une ligne commune.
    let conteneur = c.el.querySelector('.parametres');
    if (!info.courbe) {
      el.classList.add('compact');
      conteneur = c.el.querySelector('.secondaires') || c.el.querySelector('.parametres').insertAdjacentElement(
          'afterend', Object.assign(document.createElement('div'), { className: 'secondaires' }));
    }
    if (info.dansSystolique) el.hidden = true;
    const suivant = [...conteneur.children].find((x) => Number(x.dataset.ordre) > info.ordre);
    conteneur.insertBefore(el, suivant || null);
    // intervalle : écart moyen entre deux mesures (ms), sert à régler le retard de la courbe.
    p = { type, libelle: libelle || type, unite: unite || '', points: [], intervalle: 1000, el, carte: c,
          canvas: el.querySelector('.trace'), valeurEl: el.querySelector('.valeur'), plageEl: el.querySelector('.plage') };
    c.parametres.set(type, p);
    majPlage(p);
    // Au chargement, toutes les courbes arrivent en une requête (chargerRecentes) ; ensuite, seule une carte
    // créée en cours de route (nouveau patient, paramètre apparu) va chercher sa dernière minute.
    if (recentesChargees) chargerHistoriqueCarte(c, p);
    return p;
  }

  function abreviation(type, libelle) {
    return infoType(type).abr || libelle || type;
  }

  function majPlage(p) {
    const patient = p.carte?.patientId;
    const types = p.type === 'PRESSION_SYSTOLIQUE' ? [p.type, 'PRESSION_DIASTOLIQUE'] : [p.type];
    p.plageEl.textContent = types.map((t) => textePlage(patient, t)).filter(Boolean).join(' / ');
    const regle = types.map((t) => sejours.get(patient)?.reglages?.[t]).find(Boolean);
    p.plageEl.classList.toggle('reglee', Boolean(regle));
    p.plageEl.title = regle ? `Seuils d'alerte réglés par ${regle.par}` : 'Seuils d\'alerte';
    if (p.type === 'PRESSION_DIASTOLIQUE') { const sys = p.carte?.parametres.get('PRESSION_SYSTOLIQUE'); if (sys) majPlage(sys); }
  }

  function textePlage(patientId, type) {
    const s = seuilDe(patientId, type);
    return s ? `${limite(s.min, type)}–${limite(s.max, type)}` : '';
  }

  /** Limite d'un seuil : sans décimale inutile (« 38 »), mais jamais arrondie (« 110,5 »). */
  const limite = (v, type) => nombre(v, Number.isInteger(v) ? 0 : Math.max(1, infoType(type).dec));

  /**
   * Courbes de la dernière minute de tous les patients en UNE requête (P-01). Avant : une requête /api/historique
   * par carte et par paramètre, ≈ 1 000 à 170 patients, servies 6 par 6 par le navigateur.
   */
  let recentesChargees = false;
  async function chargerRecentes() {
    const liste = await lireJson('/api/recentes?secondes=' + Math.ceil((FENETRE_CARTE_MS + RETARD_MAX_MS) / 1000 + 5));
    if (liste) {
      for (const s of liste) {
        const c = carte(s.chambre, s.patientId, s.appareilId);
        const p = parametre(c, s.type, s.libelle, s.unite);
        const deja = new Set(p.points.map((x) => x.t));
        let t = s.t0;
        for (let i = 0; i < s.v.length; i++) {
          if (i > 0) t += s.dt[i - 1];
          if (!deja.has(t)) p.points.push({ t, v: s.v[i] });
        }
        p.points.sort((a, b) => a.t - b.t);
        const derniere = p.points.at(-1)?.t || 0;
        c.derniere = Math.max(c.derniere, derniere);
        c.derniereHorodatage = Math.max(c.derniereHorodatage || 0, derniere);
        c.historiqueCharge = true;
        cartesSales.add(c);
      }
    }
    // Échec (ancien serveur sans /api/recentes) : chaque carte retombe sur sa propre requête.
    const echec = !liste;
    recentesChargees = true;
    if (echec) for (const c of chambres.values()) for (const p of c.parametres.values()) chargerHistoriqueCarte(c, p);
  }

  async function chargerHistoriqueCarte(c, p) {
    const liste = await lireJson(`/api/historique?patient=${encodeURIComponent(c.patientId)}&type=${p.type}&minutes=1`);
    if (!liste) return;
    const deja = new Set(p.points.map((x) => x.t));
    for (const m of liste) if (!deja.has(m.horodatage)) p.points.push({ t: m.horodatage, v: m.valeur });
    p.points.sort((a, b) => a.t - b.t);
    // Une carte créée au chargement (par une alerte) apprend ici depuis quand l'appareil se tait.
    if (p.points.length) {
      const t = p.points.at(-1).t;
      if (t > c.derniere) {
        c.derniere = t;
        c.el.querySelector('.derniere').textContent = fmtHeure.format(t);
        if (p.valeurEl.textContent === '—') p.valeurEl.textContent = texteValeur(c, p);
      }
    }
    c.historiqueCharge = true;
    majEtatCarte(c);
    planifierRedessin(c.chambre);
  }

  /** Retard d'affichage de la courbe : un intervalle de mesure, pour avoir toujours le point suivant. */
  const retardCourbe = (p) => Math.min(RETARD_MAX_MS, Math.max(RETARD_MIN_MS, p.intervalle * 1.1));

  function dessinerParametreCarte(c, p, maintenant = Date.now()) {
    if (!infoType(p.type).courbe && PARAMETRES[p.type]) return;   // case chiffrée, pas de courbe
    const muet = activeDe(c.patientId, p.type)?.niveau === 'SIGNAL_PERDU';
    const enAlerte = c.el.classList.contains('HAUTE') || c.el.classList.contains('BASSE');
    const coul = muet || (c.el.classList.contains('silencieuse') && !enAlerte) ? C.silence : couleurType(p.type);
    // La fenêtre glisse en continu ; la courbe a un intervalle de retard sur le chiffre affiché.
    const fin = maintenant - retardCourbe(p);
    tracerSerie(p.canvas, { type: p.type, points: p.points, debut: fin - FENETRE_CARTE_MS, fin, couleurLigne: coul, tRendu: fin,
                            seuil: seuilDe(c.patientId, p.type) });
  }

  function majEtatCarte(c) {
    const actives = activesDe(c.patientId);
    const cliniques = actives.filter(estClinique);
    const niveau = cliniques.some((a) => a.niveau === 'HAUTE') ? 'HAUTE' : cliniques.length ? 'BASSE' : null;
    const critique = cliniques.some((a) => a.gravite === 'CRITIQUE');
    const signalPerdu = actives.some((a) => a.niveau === 'SIGNAL_PERDU');
    const silencieuse = signalPerdu || ((c.derniere > 0 || c.historiqueCharge) && Date.now() - c.derniere > SILENCE_MS);
    const toutesAcquittees = actives.length > 0 && actives.every((a) => acquittees.has(a.id));
    // Rien n'a changé depuis la dernière fois : on ne touche pas au DOM (évite des recalculs de mise en page).
    const escalade = actives.reduce((n, a) => Math.max(n, niveauEscalade(a)), 0);
    let signature = `${niveau}|${critique}|${signalPerdu}|${silencieuse}|${toutesAcquittees}|${escalade}`;
    for (const p of c.parametres.values()) {
      const a = activeDe(c.patientId, p.type);
      signature += `|${p.type}:${a?.niveau}:${a?.gravite}`;
    }
    if (signature === c.signature) return;
    c.signature = signature;
    c.el.classList.toggle('HAUTE', niveau === 'HAUTE');
    c.el.classList.toggle('BASSE', niveau === 'BASSE');
    c.el.classList.toggle('CRITIQUE', critique);
    c.el.classList.toggle('SIGNAL_PERDU', signalPerdu);
    c.el.classList.toggle('acquittee', toutesAcquittees);
    c.el.classList.toggle('escaladee', escalade > 0);
    c.el.classList.toggle('silencieuse', silencieuse);
    c.el.querySelector('.silence').hidden = !silencieuse;
    c.el.querySelector('.etat').textContent = critique ? '!!! Critique' : niveau ? '!! Alerte'
        : signalPerdu ? '! Signal perdu' : silencieuse ? 'Hors ligne' : 'Stable';
    for (const p of c.parametres.values()) {
      marquerAlerte(p.el, alerteAffichee(c.patientId, p.type));
    }
    appliquerFiltre(c);
  }

  /** Alerte à montrer dans la case d'un paramètre ; celle de la tension porte aussi la diastolique, la plus grave passe. */
  function alerteAffichee(patientId, type) {
    const a = activeDe(patientId, type);
    const d = type === 'PRESSION_SYSTOLIQUE' ? activeDe(patientId, 'PRESSION_DIASTOLIQUE') : undefined;
    return d && (!a || (estCritique(d) && !estCritique(a))) ? d : a;
  }

  function marquerAlerte(el, a) {
    for (const n of ['HAUTE', 'BASSE', 'SIGNAL_PERDU']) el.classList.toggle(n, a?.niveau === n);
    el.classList.toggle('CRITIQUE', Boolean(a) && estCritique(a));
  }

  function appliquerFiltre(c) {
    const enAlerte = c.el.classList.contains('HAUTE') || c.el.classList.contains('BASSE') || c.el.classList.contains('SIGNAL_PERDU');
    const silencieuse = c.el.classList.contains('silencieuse');
    c.el.hidden = !chambreAffichee(c.chambre) || (filtre === 'alerte' && !enAlerte) || (filtre === 'silence' && !silencieuse);
  }

  // ------------------------------------------------------------------ événements reçus
  function recevoirMesure(m) {
    const c = carte(m.chambre, m.patientId, m.appareilId);
    const p = parametre(c, m.type, m.libelle, m.unite);
    const precedent = p.points.at(-1);
    if (precedent && m.horodatage <= precedent.t) {
      // Mesure en retard (reconnexion) : insertion à sa place, la courbe reste ordonnée.
      const i = p.points.findIndex((x) => x.t >= m.horodatage);
      if (p.points[i].t !== m.horodatage) p.points.splice(i, 0, { t: m.horodatage, v: m.valeur });
    } else {
      if (precedent) {
        const ecart = m.horodatage - precedent.t;
        if (ecart > 0 && ecart < 10000) p.intervalle = p.intervalle * 0.8 + ecart * 0.2;
      }
      p.points.push({ t: m.horodatage, v: m.valeur });
    }
    const limite = Date.now() - FENETRE_CARTE_MS - RETARD_MAX_MS - 5000;
    while (p.points.length && p.points[0].t < limite) p.points.shift();
    c.derniere = Date.now();
    c.derniereHorodatage = Math.max(c.derniereHorodatage || 0, m.horodatage);
    compterMesure();
    cartesSales.add(c);   // DOM mis à jour à la prochaine image
    if (detail.chambre === c.chambre) {
      const serie = detail.series.get(m.type);
      if (serie) serie.points.push({ t: m.horodatage, v: m.valeur });
      if (detail.minutes > 10) planifierRedessin('detail');
    }
  }

  function recevoirAlerte(a, enDirect) {
    const cle = cleAlerte(a);
    if (a.id == null && numeros.has(cle)) return;   // photo serveur prise juste avant que le numéro arrive
    if (a.fin == null && fermees.has(cle)) return;
    if (a.fin != null) fermees.add(cle);
    if (recuesPendantChargement && enDirect) recuesPendantChargement.add(cle);
    // Alerte enregistrée en base : elle remplace sa version provisoire (sans id).
    const k = cleProvisoire(a);
    const provisoire = a.id != null ? alertes.get(k) : undefined;
    if (a.id != null) numeros.set(k, a.id);
    if (a.id != null && aAcquitter.delete(k) && a.fin == null) acquitter([a], a.chambre);
    if (a.fin != null) aAcquitter.delete(k);
    if (provisoire) {
      alertes.delete(k);
      if (escalades.has(k)) { escalades.set(cle, escalades.get(k)); escalades.delete(k); }
    }
    if (a.fin != null) escalades.delete(cle);
    const avant = alertes.get(cle) || provisoire;
    alertes.set(cle, a);
    invaliderActives();
    const c = carte(a.chambre, a.patientId);
    if (a.type) parametre(c, a.type, a.libelle, a.unite);
    if (enDirect) {
      const nom = (a.libelle || a.type).toLowerCase();
      if (a.fin == null && !avant) {
        annoncer('annonce-alerte', a.niveau === 'SIGNAL_PERDU'
            ? `Signal perdu, chambre ${a.chambre}, ${nom}`
            : `Alerte ${libelleNiveau(a).toLowerCase()}, chambre ${a.chambre}, ${nom} ${valeurAffichee(a.valeurDeclenchement, a.type)} ${a.unite || ''}`);
      } else if (a.fin != null && avant && avant.fin == null) {
        annoncer('annonce-info', `Fin d'alerte, chambre ${a.chambre}, ${nom}`);
      }
    }
    majEtatCarte(c);
    planifierRedessin(c.chambre);
    majAlertesGlobales();
  }

  function annoncer(id, texte) {
    const zone = $(id);
    zone.textContent = '';
    setTimeout(() => { zone.textContent = texte; }, 50);
  }

  /** Mesures reçues par seconde sur la dernière minute (débit affiché), en anneau de 60 cases. */
  const parSeconde = { cases: new Array(60).fill(0), seconde: Math.floor(Date.now() / 1000) };
  function tournerSecondes() {
    const s = Math.floor(Date.now() / 1000);
    for (let i = 0, n = Math.min(60, s - parSeconde.seconde); i < n; i++) parSeconde.cases[(parSeconde.seconde + 1 + i) % 60] = 0;
    parSeconde.seconde = s;
  }
  function compterMesure() {
    statsRendu.mesures++;
    tournerSecondes();
    parSeconde.cases[parSeconde.seconde % 60]++;
    tournerSeaux();
    debit.seaux[debit.seaux.length - 1]++;
  }
  function tournerSeaux() {
    const courant = Math.floor(Date.now() / SEAU_DEBIT_MS);
    const ecart = Math.min(NB_SEAUX_DEBIT, courant - debit.seauCourant);
    for (let i = 0; i < ecart; i++) { debit.seaux.shift(); debit.seaux.push(0); }
    debit.seauCourant = courant;
  }

  // ------------------------------------------------------------------ bandeau, indicateurs, journal
  /** Les vues globales (bandeau, indicateurs, journal) sont reconstruites par la boucle de rendu, au plus 4 fois/s. */
  let alertesSales = false;
  function majAlertesGlobales() {
    alertesSales = true;
    // Le son ne passe pas par la boucle de rendu : elle s'arrête quand l'onglet est caché, l'alarme non.
    if (sonPrevu) return;
    sonPrevu = true;
    queueMicrotask(() => { sonPrevu = false; majSon(); });
  }
  let sonPrevu = false;
  function majSon(initial = false) {
    alarme.mettreAJour([...alertes].filter(([, a]) => estActive(a) && !acquittees.has(a.id)).map(([, a]) => ({
      cle: cleProvisoire(a),   // la même avec et sans id : l'alerte ne sonne pas deux fois
      motif: estCritique(a) ? 'critique' : estClinique(a) ? 'avertissement' : 'technique', escalade: niveauEscalade(a),
    })), initial);
  }
  function appliquerAlertesGlobales() {
    alertesSales = false;
    majBandeau();
    majAppelMedecin();
    majIndicateurs();
    majBadge();
    if (vue === 'journal') majJournal();
    if (detail.chambre) majDetailAlertes();
  }

  /**
   * Barre rouge, jaune ou bleue sous l'en-tête, dans toutes les vues : l'alerte la plus urgente que personne n'a prise en
   * compte. La retire de la liste : le bandeau ne montre que les autres. Si le médecin est appelé, sa barre la remplace.
   */
  let urgence = null;
  function majUrgence(actives) {
    const a = actives[0] && !acquittees.has(actives[0].id) ? actives.shift() : null;
    urgence = a;
    const appele = a && niveauEscalade(a) === ESCALADE_MEDECIN;
    $('urgence').hidden = !a || appele;
    if (!a) return;
    const s = sejours.get(a.patientId);
    $('urgence').className = `urgence ${classesAlerte(a)}`;
    $('urgence-marque').textContent = marqueGravite(a);
    $('urgence-titre').textContent = a.niveau === 'SIGNAL_PERDU' ? `${abreviation(a.type, a.libelle)} : signal perdu`
        : `${abreviation(a.type, a.libelle)} ${a.niveau === 'HAUTE' ? 'trop haute' : 'trop basse'} : ${valeurAffichee(a.valeurDeclenchement, a.type)} ${a.unite || ''}`;
    $('urgence-detail').textContent = `${lieu(a.chambre)}${s ? ` · ${s.nom.toLocaleUpperCase('fr-FR')} ${s.prenom}` : ''} · depuis ${
      duree(Date.now() - a.debut)}${niveauEscalade(a) ? ' · sans réponse' : ''}`;
    $('urgence-acquitter').disabled = acquittementDemande(a);
    $('urgence-acquitter').textContent = acquittementDemande(a) ? 'Envoi…' : 'Acquitter';
  }

  /**
   * Alertes affichées dans le bandeau replié (P-07) : à 170 patients, 69 alertes occupaient tout le premier écran et
   * cachaient les patients. Les plus urgentes d'abord ; le reste derrière un bouton, dans une zone qui défile.
   */
  const BANDEAU_MAX = matchMedia('(max-width: 640px)').matches ? 2 : 8;   // un téléphone n'affiche qu'une puce par ligne
  let bandeauDeplie = false;
  function majBandeau() {
    const actives = toutesActives().map((a) => [rang(a), a]).sort((x, y) => x[0] - y[0] || x[1].debut - y[1].debut).map((x) => x[1]);
    const total = actives.length;
    majUrgence(actives);
    const bandeau = $('bandeau');
    bandeau.hidden = actives.length === 0;
    const critiques = actives.filter((a) => estCritique(a) && !acquittees.has(a.id)).length;
    const pluriel = actives.length > 1 ? 's' : '';
    $('bandeau-titre').textContent = `${actives.length} ${actives.length < total ? `autre${pluriel} ` : ''}alerte${pluriel} en cours`
        + (critiques ? `, dont ${critiques} critique${critiques > 1 ? 's' : ''}` : '');
    // Une seule en trop ne vaut pas un bouton.
    const replie = !bandeauDeplie && actives.length > BANDEAU_MAX + 1;
    const visibles = replie ? actives.slice(0, BANDEAU_MAX) : actives;
    const plus = $('bandeau-plus');
    plus.hidden = actives.length <= BANDEAU_MAX + 1;
    plus.textContent = replie ? `+ ${actives.length - BANDEAU_MAX} autres` : 'Réduire';
    plus.setAttribute('aria-expanded', String(!replie));
    const liste = $('liste-alertes');
    $('bandeau').classList.toggle('nombreuses', !plus.hidden);
    liste.classList.toggle('depliee', !replie && actives.length > BANDEAU_MAX + 1);
    const defilement = liste.scrollTop;
    liste.replaceChildren(...visibles.map((a) => {
      const li = document.createElement('li');
      const b = document.createElement('button');
      const escalade = niveauEscalade(a);
      b.type = 'button';
      b.className = `${classesAlerte(a)}${acquittees.has(a.id) ? ' acquittee' : ''}${escalade ? ' escaladee' : ''}`;
      if (acquittees.has(a.id)) b.title = texteAcquittement(a.id);
      b.dataset.chambre = a.chambre;
      b.innerHTML = '<span class="niveau pilule"></span><span class="quoi"></span><span class="sans-reponse"></span><span class="duree"></span>';
      b.querySelector('.niveau').textContent = `${marqueGravite(a)} ${libelleNiveau(a)}`;
      b.querySelector('.quoi').textContent = a.niveau === 'SIGNAL_PERDU'
          ? `${lieu(a.chambre)} · ${abreviation(a.type, a.libelle)} · aucune mesure`
          : `${lieu(a.chambre)} · ${abreviation(a.type, a.libelle)} ${valeurAffichee(a.valeurDeclenchement, a.type)} ${a.unite || ''}`;
      b.querySelector('.sans-reponse').textContent = escalade === ESCALADE_MEDECIN ? 'médecin appelé' : escalade ? 'sans réponse' : '';
      b.querySelector('.duree').dataset.debut = a.debut;
      b.querySelector('.duree').textContent = duree(Date.now() - a.debut);
      b.addEventListener('click', () => ouvrirDetail(a.chambre));
      li.appendChild(b);
      return li;
    }));
    liste.scrollTop = defilement;
  }

  /** Bandeau d'appel : la plus ancienne alerte arrivée au niveau « médecin », avec de quoi agir tout de suite. */
  function majAppelMedecin() {
    const appels = toutesActives().filter((a) => niveauEscalade(a) === ESCALADE_MEDECIN);
    const bloc = $('appel-medecin');
    bloc.hidden = appels.length === 0;
    if (!appels.length) return;
    const a = appels[0];
    const s = sejours.get(a.patientId);
    $('appel-titre').textContent = session.role === 'MEDECIN' ? 'Vous êtes appelé' : 'Médecin appelé';
    $('appel-texte').textContent = `${lieu(a.chambre)}${s ? ` · ${s.nom.toLocaleUpperCase('fr-FR')} ${s.prenom}` : ''} · ${
      libelleNiveau(a).toLowerCase()} · ${a.niveau === 'SIGNAL_PERDU' ? `${abreviation(a.type, a.libelle)} aucune mesure`
      : `${abreviation(a.type, a.libelle)} ${valeurAffichee(a.valeurDeclenchement, a.type)} ${a.unite || ''}`} · sans réponse depuis ${
      duree(Date.now() - a.debut)}${s?.medecin ? ` · ${s.medecin}` : ''}${appels.length > 1 ? ` · et ${appels.length - 1} autre${appels.length > 2 ? 's' : ''}` : ''}`;
    $('appel-ouvrir').dataset.chambre = a.chambre;
  }

  /** Le serveur signale une alerte restée sans réponse. */
  function recevoirEscalade(e) {
    const cle = cleAlerte(e.alerte);
    if (fermees.has(cle)) return;
    escalades.set(cle, { niveau: e.niveau, a: e.a });
    annoncer('annonce-alerte', `${e.niveau === ESCALADE_MEDECIN ? 'Médecin appelé' : 'Alerte sans réponse'}, chambre ${e.alerte.chambre}`);
    const c = chambres.get(e.alerte.chambre);
    if (c) majEtatCarte(c);
    majAlertesGlobales();
  }

  async function chargerEscalades() {
    const liste = await lireJson('/api/escalades');
    if (!liste) return;
    escalades.clear();
    for (const e of liste) escalades.set(cleAlerte(e.alerte), { niveau: e.niveau, a: e.a });
    for (const c of chambres.values()) majEtatCarte(c);
    majAlertesGlobales();
  }

  function majBadge() {
    const n = toutesActives().filter((a) => !acquittees.has(a.id)).length;
    const badge = $('badge-alertes');
    badge.hidden = n === 0;
    badge.textContent = n;
    document.title = n ? `(${n}) MedMon · Poste de surveillance` : 'MedMon · Poste de surveillance';
  }

  function majIndicateurs() {
    const toutes = [...chambres.values()].filter((c) => chambreAffichee(c.chambre));
    const total = toutes.length;
    const enLigne = toutes.filter((c) => Date.now() - c.derniere <= SILENCE_MS).length;
    const actives = toutesActives();
    const critiques = actives.filter(estCritique).length;
    const signaux = actives.filter((a) => !estClinique(a)).length;
    const avertissements = actives.length - critiques - signaux;
    const enAlerte = new Set(actives.map((a) => a.chambre).filter(chambreAffichee)).size;

    $('kpi-patients').textContent = total;
    $('kpi-patients-detail').textContent = total ? `${total - enAlerte} stables · ${enAlerte} en alerte` : 'En attente des appareils';
    $('kpi-alertes').textContent = actives.length;
    $('kpi-alertes-bloc').classList.toggle('actif', actives.length > 0);
    for (const [nom, n] of [['critique', critiques], ['avertissement', avertissements], ['signal', signaux]]) $(`rep-${nom}`).style.flexGrow = n;
    $('kpi-critiques').textContent = critiques;
    $('kpi-avertissements').textContent = avertissements;
    $('kpi-signaux').textContent = signaux;
    for (const [nom, n] of [['alerte', actives.length], ['critique', critiques], ['avertissement', avertissements]]) {
      $(`kpi-${nom}s-nom`).textContent = n > 1 ? `${nom}s` : nom;
    }
    $('compte-tous').textContent = total;
    $('rep-normal').style.flexGrow = Math.max(0, total - enAlerte);
    $('kpi-appareils').textContent = enLigne;
    $('kpi-appareils-total').textContent = `/${total}`;
    $('kpi-jauge').style.width = total ? `${(enLigne / total) * 100}%` : '0';
    $('kpi-appareils-detail').textContent = total - enLigne ? `${total - enLigne} silencieux` : total ? 'Tous connectés' : '—';
    $('compte-alerte').textContent = enAlerte;
    $('compte-silence').textContent = total - enLigne;

    tournerSeaux();
    tournerSecondes();
    $('kpi-debit').textContent = parSeconde.cases.reduce((a, b) => a + b, 0);
    sparkline($('kpi-sparkline'), debit.seaux.slice(0, -1));
  }

  function majJournal() {
    const toutes = [...alertes.values()].filter((a) => chambreAffichee(a.chambre));
    const liste = toutes.filter((a) => (filtreJournal === 'cours' ? estActive(a) : filtreJournal === 'critiques' ? estCritique(a) : true))
        .sort((a, b) => b.debut - a.debut);
    const corps = $('journal-corps');
    corps.replaceChildren(...liste.map((a) => {
      const tr = document.createElement('tr');
      tr.tabIndex = 0;
      tr.dataset.chambre = a.chambre;
      const cellules = [
        [fmtHeure.format(a.debut), 'heure'],
        [plusieursServices() ? `${a.chambre} ${serviceCourt(serviceDeChambre.get(a.chambre))}`.trim() : a.chambre, ''],
        [nomCourt(a.patientId), ''],
        [a.libelle || a.type, ''],
        [null, 'niveau'],
        [`${valeurAffichee(a.valeurDeclenchement, a.type)} ${a.unite || ''}`, 'num'],
        [duree((a.fin ?? Date.now()) - a.debut), 'num'],
        [null, 'col-statut'],
      ];
      for (const [texte, classe] of cellules) {
        const td = document.createElement('td');
        if (classe) td.className = classe;
        if (classe === 'niveau') {
          const s = document.createElement('span'); s.className = `pilule ${classesAlerte(a)}`; s.textContent = `${marqueGravite(a)} ${libelleNiveau(a)}`; td.appendChild(s);
        } else if (classe === 'col-statut') {
          const s = document.createElement('span');
          s.className = `statut ${a.fin == null ? 'active' : 'terminee'}`;
          s.textContent = a.fin == null ? (acquittees.has(a.id) ? `En cours · ${texteAcquittement(a.id)}` : 'En cours') : `Terminée à ${fmtHeure.format(a.fin)}`;
          td.appendChild(s);
          if (a.id != null) {
            const b = document.createElement('button');
            b.type = 'button';
            b.className = 'bouton-lien';
            b.textContent = 'Revoir';
            b.title = 'Mesures de 5 min avant à 5 min après le début';
            b.addEventListener('click', (e) => { e.stopPropagation(); revoirAlerte(a.id); });
            td.appendChild(b);
          }
        } else td.textContent = texte;
        tr.appendChild(td);
      }
      tr.addEventListener('click', () => ouvrirDetail(a.chambre));
      tr.addEventListener('keydown', (e) => { if (e.key === 'Enter') ouvrirDetail(a.chambre); });
      return tr;
    }));
    $('journal-vide').hidden = liste.length > 0;
    $('journal-vide').textContent = toutes.length ? 'Aucune alerte ne correspond à ce filtre.' : 'Aucune alerte sur les dernières 24 heures.';
    const actives = liste.filter(estActive).length;
    $('journal-resume').textContent = liste.length ? `${liste.length} alerte${liste.length > 1 ? 's' : ''}, dont ${actives} en cours` : '';
  }

  // ------------------------------------------------------------------ vue détail
  function ouvrirDetail(chambre) {
    const c = chambres.get(chambre);
    if (!c) return;
    detail.retourFocus = document.activeElement;
    detail.chambre = chambre;
    detail.series = new Map();
    $('detail-chambre').textContent = plusieursServices() && serviceDeChambre.has(chambre) ? `${chambre} · ${nomService(serviceDeChambre.get(chambre))}` : chambre;
    majDossier();
    $('export-fhir').href = `/fhir/Patient/${encodeURIComponent(c.patientId)}/$everything`;
    $('export-hl7').href = `/hl7/oru?patient=${encodeURIComponent(c.patientId)}`;
    $('export-fhir').download = `fhir-${c.patientId}.json`;
    $('export-hl7').download = `oru-${c.patientId}.hl7`;
    $('export-pdf').hidden = !sejours.has(c.patientId);
    $('export-pdf').href = urlBilanPdf(sejours.get(c.patientId)?.sejour);
    $('voile').hidden = false;
    $('detail').hidden = false;
    $('detail-fermer').focus();
    ondes.ouvrir(c.patientId);
    construireTuiles(c);
    if (reglage?.cible === CIBLE_PATIENT) reglage = null;
    majSeuils();
    majDetailAlertes();
    $('detail-liaison').hidden = true;
    chargerLiaison();
    chargerSeriesDetail();
  }

  /** Le fuseau du navigateur : le serveur (en UTC dans un conteneur) écrirait sinon des heures décalées. */
  const urlBilanPdf = (sejour) => `/api/export/bilan?sejour=${encodeURIComponent(sejour || '')}&fuseau=${
    encodeURIComponent(Intl.DateTimeFormat().resolvedOptions().timeZone || '')}`;

  /** Mesures perdues entre le moniteur et le poste (trous dans les numéros de séquence), relues tant que le détail est ouvert. */
  async function chargerLiaison() {
    const c = chambres.get(detail.chambre);
    if (!c) return;
    const l = await lireJson(`/api/liaison?patient=${encodeURIComponent(c.patientId)}`);
    if (chambres.get(detail.chambre) !== c) return;
    const zone = $('detail-liaison');
    zone.hidden = !l;
    if (!l) return;
    const pourcent = 100 * l.perdues / (l.perdues + l.recues);
    const part = pourcent < 0.1 ? 'moins de 0,1' : nombre(pourcent, 1);
    zone.classList.toggle('pertes', l.perdues > 0);
    zone.textContent = l.perdues
      ? `${l.perdues.toLocaleString('fr-FR')} mesure${l.perdues > 1 ? 's' : ''} perdue${l.perdues > 1 ? 's' : ''} (${part} %), dernière perte à ${fmtHeure.format(l.dernierePerte)}`
      : 'Aucune mesure perdue';
  }

  function fermerDetail() {
    if (!detail.chambre) return;
    detail.chambre = null;
    if (reglage?.cible === CIBLE_PATIENT) reglage = null;
    $('voile').hidden = true;
    $('detail').hidden = true;
    ondes.fermer();
    if (detail.retourFocus && document.contains(detail.retourFocus)) detail.retourFocus.focus();
  }

  function construireTuiles(c) {
    const conteneur = $('detail-valeurs');
    const types = [...c.parametres.values()].sort((a, b) => infoType(a.type).ordre - infoType(b.type).ordre);
    if (!detail.type || !c.parametres.has(detail.type)) detail.type = types[0]?.type;
    conteneur.replaceChildren(...types.map((p) => {
      // Chaque case choisit la courbe affichée en dessous.
      const t = document.createElement('button');
      t.type = 'button';
      t.className = 'tuile';
      t.style.setProperty('--couleur-param', couleurType(p.type));
      t.dataset.type = p.type;
      t.setAttribute('aria-pressed', String(p.type === detail.type));
      t.addEventListener('click', () => {
        detail.type = p.type;
        for (const x of conteneur.children) x.setAttribute('aria-pressed', String(x.dataset.type === p.type));
        planifierRedessin('detail');
      });
      t.innerHTML = '<p class="lecture-entete"><span class="libelle"></span><span class="unite"></span></p><p class="valeur"></p><p class="plage"></p>';
      t.querySelector('.libelle').textContent = infoType(p.type).nom || p.libelle;
      t.title = p.libelle;
      t.querySelector('.unite').textContent = p.unite;
      return t;
    }));
    majPlagesDetail();
    majValeursDetail();
  }

  function majPlagesDetail() {
    const c = chambres.get(detail.chambre);
    if (!c) return;
    for (const t of $('detail-valeurs').children) {
      const plage = textePlage(c.patientId, t.dataset.type);
      t.querySelector('.plage').textContent = plage && `Seuils ${plage}`;
    }
  }

  function majValeursDetail() {
    const c = chambres.get(detail.chambre);
    if (!c) return;
    for (const t of $('detail-valeurs').children) {
      const p = c.parametres.get(t.dataset.type);
      const a = activeDe(c.patientId, t.dataset.type);
      if (reglage?.cible === CIBLE_PATIENT && reglage.type === t.dataset.type) majEssai();
      t.querySelector('.valeur').textContent = p?.points.length ? valeurAffichee(p.points.at(-1).v, p.type) : '—';
      marquerAlerte(t, a);
    }
  }

  function majDetailAlertes() {
    const c = chambres.get(detail.chambre);
    if (!c) return;
    const actives = activesDe(c.patientId);
    const bloc = $('detail-alerte');
    const a = actives.find((x) => !acquittees.has(x.id)) || actives[0];
    bloc.hidden = !a;
    if (a) {
      bloc.className = `detail-alerte ${classesAlerte(a)}`;
      $('detail-alerte-titre').textContent = a.niveau === 'SIGNAL_PERDU'
          ? `Signal perdu · ${a.libelle || a.type}` : `Alerte ${libelleNiveau(a).toLowerCase()} · ${a.libelle || a.type}`;
      $('detail-alerte-texte').textContent = (a.niveau === 'SIGNAL_PERDU'
          ? `Plus aucune mesure depuis ${fmtHeure.format(a.debut)} (dernière valeur ${valeurAffichee(a.valeurDeclenchement, a.type)} ${a.unite || ''}), depuis ${duree(Date.now() - a.debut)}`
          : `Déclenchée à ${fmtHeure.format(a.debut)} à ${valeurAffichee(a.valeurDeclenchement, a.type)} ${a.unite || ''}, en cours depuis ${duree(Date.now() - a.debut)}`)
          + (acquittees.has(a.id) ? ` · ${texteAcquittement(a.id)}` : '')
          + (niveauEscalade(a) === ESCALADE_MEDECIN ? ' · médecin appelé' : niveauEscalade(a) ? ' · sans réponse, rappel envoyé' : '');
      const bouton = $('detail-acquitter');
      const deja = actives.every((x) => acquittees.has(x.id));
      const envoi = !deja && actives.every((x) => acquittees.has(x.id) || acquittementDemande(x));
      bouton.disabled = deja || envoi;
      bouton.textContent = deja ? 'Acquittée' : envoi ? 'Envoi…' : 'Acquitter';
    }
    const liste = [...alertes.values()].filter((x) => x.patientId === c.patientId).sort((x, y) => y.debut - x.debut);
    const ul = $('detail-alertes');
    if (!liste.length) {
      const li = document.createElement('li'); li.className = 'aucune'; li.textContent = 'Aucune alerte sur les dernières 24 heures.';
      ul.replaceChildren(li);
    } else {
      ul.replaceChildren(...liste.map((x) => {
        const li = document.createElement('li');
        li.innerHTML = '<span class="heure"></span><span class="pilule"></span><span class="quoi"></span><span class="fin"></span>';
        li.querySelector('.heure').textContent = fmtHeure.format(x.debut);
        li.querySelector('.pilule').className = `pilule ${classesAlerte(x)}`;
        li.querySelector('.pilule').textContent = `${marqueGravite(x)} ${libelleNiveau(x)}`;
        li.querySelector('.quoi').textContent = `${abreviation(x.type, x.libelle)} ${valeurAffichee(x.valeurDeclenchement, x.type)} ${x.unite || ''}`;
        li.querySelector('.fin').textContent = x.fin == null ? `en cours · ${duree(Date.now() - x.debut)}` : `durée ${duree(x.fin - x.debut)}`;
        return li;
      }));
    }
    majValeursDetail();
    planifierRedessin('detail');
  }

  async function chargerSeriesDetail() {
    const c = chambres.get(detail.chambre);
    if (!c) return;
    const chambreDemandee = detail.chambre, minutes = detail.minutes;
    const patient = encodeURIComponent(c.patientId);
    // Un point toutes les 5 min sur 24 h, toutes les heures sur 7 jours : au plus 360 points par courbe.
    const pas = minutes > 1440 ? 60 : minutes > 360 ? 5 : 1;
    // Toutes les requêtes partent ensemble (P-05) : avant, elles s'enchaînaient (6 à 12 allers-retours
    // à l'ouverture du détail, soit ≈ 1 à 2 s à 150 ms de latence).
    const series = await Promise.all([...c.parametres.values()].map(async (p) => {
      // Mesures brutes pour les 10 dernières minutes ; au-delà, résumés par minute (les brutes anciennes sont
      // purgées par le budget de stockage, et les relire toutes coûterait cher à la base).
      const [brutes, resumes] = await Promise.all([
        lireJson(`/api/historique?patient=${patient}&type=${p.type}&minutes=${Math.min(minutes, 10)}`),
        minutes > 10 ? lireJson(`/api/tendance?patient=${patient}&type=${p.type}&heures=${Math.ceil(minutes / 60)}&pas=${pas}`) : null,
      ]);
      let points = (brutes || []).map((m) => ({ t: m.horodatage, v: m.valeur }));
      if (minutes > 10) {
        // Un résumé large (pas de 5 min ou 1 h) contient déjà les dernières minutes : on ne garde que la dernière mesure.
        if (pas > 1) points = points.slice(-1);
        const debutBrutes = points.length ? points[0].t : Infinity;
        const largeur = pas * 60000, depuis = Date.now() - minutes * 60000;
        const anciens = (resumes || []).filter((a) => a.minute + largeur > depuis && (pas > 1 || a.minute + largeur <= debutBrutes))
            .map((a) => ({ t: Math.min(a.minute + largeur / 2, debutBrutes - 1), v: a.moyenne, min: a.min, max: a.max }));
        points = anciens.concat(points);
      }
      return { type: p.type, unite: p.unite, points };
    }));
    if (detail.chambre !== chambreDemandee || detail.minutes !== minutes) return;   // l'utilisateur a changé d'avis
    for (const s of series) detail.series.set(s.type, s);
    planifierRedessin('detail');
  }

  function dessinerDetail(avecStats = true) {
    const c = chambres.get(detail.chambre);
    if (!c) return;
    const type = c.parametres.has(detail.type) ? detail.type : [...c.parametres.keys()][0];
    const serie = detail.series.get(type);
    const canvas = $('detail-canvas');
    if (!serie) { preparer(canvas); return; }
    const p = c.parametres.get(type);
    const continu = detail.minutes <= 10;
    const fin = Date.now() - (continu ? retardCourbe(p) : 0), debutPeriode = fin - detail.minutes * 60000;
    // Si l'historique est plus court que la période choisie, on cadre sur les données disponibles
    // (au moins 1 minute) plutôt que d'écraser la courbe contre le bord droit.
    const premier = serie.points.find((p) => p.t >= debutPeriode)?.t;
    const debut = premier ? Math.max(debutPeriode, Math.min(premier - 5000, fin - 60000)) : debutPeriode;
    const periodes = [...alertes.values()].filter((a) => a.patientId === c.patientId && a.type === serie.type);
    tracerSerie(canvas, {
      type: serie.type, points: serie.points, debut, fin, axes: true, periodesAlerte: periodes,
      couleurLigne: couleurType(serie.type), tRendu: continu ? fin : null, seuil: seuilDe(c.patientId, serie.type),
      bande: detail.minutes > 10,
    });
    $('legende-bande').hidden = detail.minutes <= 10;
    if (!avecStats) return;
    // Statistiques sur la période affichée ; un résumé compte par son minimum et son maximum, pas par sa moyenne.
    const vus = serie.points.filter((p) => p.t >= debutPeriode);
    const s = seuilDe(c.patientId, serie.type);
    const hors = s ? vus.filter((p) => (p.min ?? p.v) < s.min || (p.max ?? p.v) > s.max).length : 0;
    const stats = vus.length ? [
      ['Minimum', `${valeurAffichee(Math.min(...vus.map((p) => p.min ?? p.v)), serie.type)} ${serie.unite}`],
      ['Maximum', `${valeurAffichee(Math.max(...vus.map((p) => p.max ?? p.v)), serie.type)} ${serie.unite}`],
      ['Moyenne', `${nombre(vus.reduce((a, p) => a + p.v, 0) / vus.length, 1)} ${serie.unite}`],
      [detail.minutes > 10 ? 'Temps avec un écart' : 'Hors plage', `${nombre((hors / vus.length) * 100, 0)} %`],
    ] : [['Mesures', 'aucune sur la période']];
    $('detail-stats').replaceChildren(...stats.map(([dt, dd]) => {
      const div = document.createElement('div');
      const t = document.createElement('dt'); t.textContent = dt;
      const d = document.createElement('dd'); d.textContent = dd;
      div.append(t, d);
      return div;
    }));
  }

  /**
   * Acquittement enregistré par le serveur (qui, quand), noté au journal d'audit et diffusé à tous les écrans :
   * l'infirmière du poste voisin voit tout de suite que l'alerte est prise en compte.
   * Une alerte qui n'a pas encore son numéro est retenue, et acquittée dès qu'il arrive (recevoirAlerte). D'ici là elle
   * continue de sonner : les autres écrans ne savent pas encore que quelqu'un s'en occupe.
   */
  async function acquitter(liste, chambre) {
    let ok = 0;
    let retenues = 0;
    for (const a of liste) {
      const id = a.id ?? numeros.get(cleProvisoire(a));   // numéro arrivé entre l'appui et le relâchement
      if (id == null) { aAcquitter.add(cleProvisoire(a)); retenues++; continue; }
      if (acquittees.has(id)) continue;
      try {
        const r = await poster('/api/alertes/acquitter', { id });
        if (!r) return;
        if (r.ok) { recevoirAcquittement(await r.json()); ok++; }
      } catch (e) { console.error('acquittement impossible', e); }
    }
    if (retenues) majAlertesGlobales();
    if (retenues && !ok) return;   // le résultat sera annoncé à l'envoi
    annoncer('annonce-info', ok ? `Alerte acquittée, chambre ${chambre}` : `Acquittement impossible, chambre ${chambre}`);
  }

  function acquitterDetail() {
    const c = chambres.get(detail.chambre);
    if (c) acquitter(activesDe(c.patientId), c.chambre);
  }

  /** Action envoyée au serveur. L'en-tête X-Medmon-Action prouve qu'elle vient de nos pages. null : session expirée. */
  async function poster(url, champs) {
    const r = await fetch(url, {
      method: 'POST', credentials: 'same-origin',
      headers: { 'Content-Type': 'application/x-www-form-urlencoded', 'X-Medmon-Action': '1' },
      body: new URLSearchParams(champs).toString(),
    });
    if (r.status === 401) { location.href = '/connexion.html'; return null; }
    return r;
  }

  // ------------------------------------------------------------------ seuils d'alerte : patient (ADR 0025), service (ADR 0027)
  /** Réglage ouvert : { cible, type, el (formulaire), origine } ; un seul à la fois. */
  let reglage = null;
  /** Seuils du service : { seuils, origine (configuration), reglages }. */
  let service = null;
  const CHAMPS_SEUIL = ['critiqueMin', 'min', 'max', 'critiqueMax'];
  /** Sans liste de droits (connexion désactivée), c'est le serveur qui tranche. */
  const peut = (droit) => !Array.isArray(session.droits) || session.droits.includes(droit);

  /**
   * Les deux listes de seuils se règlent avec le même formulaire. {@code etat()} donne les seuils affichés, ceux
   * auxquels on peut revenir et les réglages déjà faits ; null si rien n'est réglable.
   */
  const CIBLE_PATIENT = {
    liste: 'seuils-liste',
    etat() {
      const c = chambres.get(detail.chambre), s = sejours.get(c?.patientId);
      return s && { seuils: s.seuils, origine: s.seuilsPathologie, reglages: s.reglages, patientId: c.patientId };
    },
    retour: (o, type) => `Revenir aux seuils de la pathologie (${limite(o.min, type)}–${limite(o.max, type)})`,
    retablir: () => envoyerReglage({ retablir: 1 }),
    essayer: essayerPatient,
    envoyer: (en, champs) => poster('/api/seuils/patient', { patient: en.patientId, type: en.type, ...champs }),
    recharger: () => chargerSejours(),   // l'événement « sejour » arrive aussi ; ceci évite d'attendre s'il se perd
    afficher: () => majSeuils(),
  };
  const CIBLE_SERVICE = {
    liste: 'seuils-service-liste',
    etat: () => service,
    retour: (o, type) => `Remettre les valeurs d'origine (${limite(o.min, type)}–${limite(o.max, type)})`,
    /** Remplit la saisie sans l'envoyer : on voit d'abord combien de patients sont touchés. */
    retablir: () => { remplirReglage(reglage.origine); majEssai(); },
    essayer: essayerService,
    envoyer: (en, champs) => poster('/api/seuils/service/regler', { type: en.type, ...champs }),
    recharger: () => chargerService(),
    afficher: () => majSeuilsService(),
  };

  /** « 50,5 » ou « 50.5 » → 50.5 ; vide → null ; illisible → NaN. */
  function lireNombre(texte) {
    const t = texte.trim().replace(',', '.');
    return t === '' ? null : /^\d{1,3}(\.\d)?$/.test(t) ? Number(t) : NaN;
  }

  /** « sous 60 ou plus de 100 ». Une saturation ne dépasse pas 100 % : cette limite haute n'est pas dite. */
  function texteLimites(bas, haut, type) {
    const muette = type === 'SATURATION_OXYGENE' && haut >= 100;
    return [bas != null && `sous ${limite(bas, type)}`, haut != null && !muette && `plus de ${limite(haut, type)}`].filter(Boolean).join(' ou ');
  }

  function majSeuils() {
    const c = chambres.get(detail.chambre);
    if (!c || reglage?.cible === CIBLE_PATIENT) return;   // un réglage en cours de saisie n'est pas effacé par une mise à jour
    const s = sejours.get(c.patientId);
    const reglable = Boolean(s) && peut('REGLER_SEUILS');
    $('seuils-note').textContent = !s ? 'Patient non identifié : seuils du service, réglables après son admission.'
        : reglable ? 'Propres à ce patient. Un changement vaut tout de suite, sur tous les écrans.'
        : 'Propres à ce patient. Seul un médecin peut les changer.';
    remplirListe(CIBLE_PATIENT, s?.seuils || seuils, s?.reglages, reglable);
  }

  function majSeuilsService() {
    if (reglage?.cible === CIBLE_SERVICE) return;
    const reglable = Boolean(service) && peut('REGLER_SEUILS');
    $('seuils-service-note').textContent = !service ? 'Seuils indisponibles : le poste ne répond pas.'
        : (plusieursServices() ? 'Les mêmes pour tous les services. ' : '')
          + (reglable ? 'Un changement vaut tout de suite, sur tous les écrans.' : 'Seul un médecin peut les changer.');
    remplirListe(CIBLE_SERVICE, service?.seuils || {}, service?.reglages, reglable);
    majExceptions();
  }

  /** Combien de patients ont d'autres seuils que ceux du service, paramètre par paramètre. */
  function majExceptions() {
    if (vue !== 'seuils-service' || !service) return;
    for (const li of $('seuils-service-liste').children) {
      const type = li.dataset.type, base = service.seuils[type];
      const autres = [...sejours.values()].filter((s) => s.seuils?.[type] && CHAMPS_SEUIL.some((n) => s.seuils[type][n] !== base[n])).length;
      ecrire(li.querySelector('.exceptions'), autres ? `${patients(autres)} sur ${sejours.size} ${autres > 1 ? 'ont' : 'a'} d'autres seuils` : '');
    }
  }

  function remplirListe(cible, connus, reglages, reglable) {
    const types = Object.keys(connus).sort((a, b) => infoType(a).ordre - infoType(b).ordre);
    $(cible.liste).replaceChildren(...types.map((type) => {
      const li = $('modele-seuil').content.firstElementChild.cloneNode(true);
      const v = connus[type], r = reglages?.[type];
      li.dataset.type = type;
      li.style.setProperty('--couleur-param', couleurType(type));
      li.querySelector('.libelle').textContent = abreviation(type, v.libelle);
      li.querySelector('.libelle').title = v.libelle;
      li.querySelector('.unite').textContent = v.unite;
      li.querySelector('.regle-alerte').textContent = `Alerte ${texteLimites(v.min, v.max, type)}`;
      const critique = texteLimites(v.critiqueMin, v.critiqueMax, type);
      li.querySelector('.regle-critique').textContent = critique ? `Critique ${critique}` : 'Pas de niveau critique';
      li.querySelector('.seuil-origine').textContent = r ? `Réglé par ${r.par}, ${fmtDateHeure.format(instantMs(r.le))}` : '';
      const b = li.querySelector('.regler');
      b.hidden = !reglable;
      b.setAttribute('aria-label', `Régler les seuils : ${v.libelle}`);
      b.addEventListener('click', () => ouvrirReglage(cible, type));
      return li;
    }));
  }

  function fermerReglage() {
    const cible = reglage?.cible;
    reglage = null;
    cible?.afficher();
  }

  function remplirReglage(valeurs) {
    for (const nom of CHAMPS_SEUIL) {
      const v = valeurs[nom];
      reglage.el[nom].value = v == null ? '' : String(v).replace('.', ',');
    }
  }

  function ouvrirReglage(cible, type) {
    fermerReglage();
    const e = cible.etat();
    if (!e) return;
    const li = $(cible.liste).querySelector(`[data-type="${type}"]`);
    const f = $('modele-reglage').content.firstElementChild.cloneNode(true);
    reglage = { cible, type, el: f, patientId: e.patientId, origine: e.origine?.[type] || e.seuils[type], libelle: e.seuils[type].libelle };
    remplirReglage(e.seuils[type]);
    for (const nom of CHAMPS_SEUIL) f[nom].addEventListener('input', majEssai);
    const retablir = f.querySelector('.retablir');
    retablir.hidden = !e.reglages?.[type];
    retablir.textContent = cible.retour(reglage.origine, type);
    retablir.addEventListener('click', cible.retablir);
    f.querySelector('.annuler').addEventListener('click', () => { fermerReglage(); focusRegler(cible, type); });
    f.addEventListener('submit', (ev) => {
      ev.preventDefault();
      if (majEssai() && !f.querySelector('[type="submit"]').disabled) {
        envoyerReglage(Object.fromEntries(CHAMPS_SEUIL.map((n) => [n, f[n].value])));
      }
    });
    li.classList.add('ouvert');
    li.append(f);
    majEssai();
    f.min.focus();
    f.scrollIntoView({ block: 'nearest' });
  }

  const focusRegler = (cible, type) => $(cible.liste).querySelector(`[data-type="${type}"] .regler`)?.focus();

  /**
   * Contrôle la saisie et dessine l'échelle ; la cible dit ensuite ce que ces seuils donneraient. Mêmes règles que le
   * serveur, qui revérifie. @return vrai si la saisie est valable.
   */
  function majEssai() {
    const { type, el: f, origine, cible } = reglage;
    const [cMin, min, max, cMax] = CHAMPS_SEUIL.map((n) => lireNombre(f[n].value));
    const erreur = [cMin, min, max, cMax].some(Number.isNaN) ? 'Saisir des nombres, avec une décimale au plus.'
        : min == null || max == null ? 'Les deux limites d\'alerte sont obligatoires.'
        : min >= max ? 'La limite basse doit être en dessous de la limite haute.'
        : cMin != null && cMin > min ? 'La limite critique basse doit être sous la limite d\'alerte basse.'
        : cMax != null && cMax < max ? 'La limite critique haute doit être au-dessus de la limite d\'alerte haute.'
        : (cMin == null && origine.critiqueMin != null) || (cMax == null && origine.critiqueMax != null)
          ? 'Une limite critique peut être déplacée, pas supprimée.' : null;
    montrerErreurReglage(erreur);
    f.querySelector('[type="submit"]').disabled = Boolean(erreur);
    const echelle = f.querySelector('.echelle');
    echelle.hidden = Boolean(erreur);
    f.querySelector('.reglage-essai').hidden = Boolean(erreur);
    if (erreur) { clearTimeout(reglage.minuterie); reglage.demande = null; return false; }

    const valeur = cible === CIBLE_PATIENT ? chambres.get(detail.chambre)?.parametres.get(type)?.points.at(-1)?.v : null;
    const marge = Math.max((max - min) * 0.35, 1);
    const lo = Math.min(cMin ?? min, valeur ?? min) - marge, hi = Math.max(cMax ?? max, valeur ?? max) + marge;
    const zones = [(cMin ?? lo) - lo, min - (cMin ?? lo), max - min, (cMax ?? hi) - max, hi - (cMax ?? hi)];
    [...echelle.children].slice(0, 5).forEach((z, i) => z.style.setProperty('flex-grow', zones[i]));
    const repere = echelle.querySelector('.repere');
    repere.hidden = valeur == null;
    if (valeur != null) repere.style.setProperty('left', `${((valeur - lo) / (hi - lo)) * 100}%`);
    cible.essayer({ type, valeur, critiqueMin: cMin, min, max, critiqueMax: cMax });
    return true;
  }

  /** Ce que donnerait la valeur actuelle du patient. */
  function essayerPatient({ type, valeur, critiqueMin, min, max, critiqueMax }) {
    const essai = reglage.el.querySelector('.reglage-essai');
    if (valeur == null) { ecrire(essai, 'Pas encore de mesure pour ce paramètre.'); return; }
    const effet = (critiqueMin != null && valeur < critiqueMin) || (critiqueMax != null && valeur > critiqueMax) ? 'une alerte critique'
        : valeur < min || valeur > max ? 'une alerte' : 'aucune alerte';
    ecrire(essai, `Valeur actuelle ${valeurAffichee(valeur, type)} : ${effet} avec ces seuils.`);
  }

  const patients = (n) => `${n} patient${n > 1 ? 's' : ''}`;

  /**
   * Combien de patients changeraient de seuil : calculé par le serveur, qui connaît les seuils de chaque maladie. On
   * ne peut enregistrer qu'après avoir reçu la réponse pour la saisie affichée.
   */
  function essayerService(essaye) {
    const en = reglage;
    const essai = en.el.querySelector('.reglage-essai'), envoi = en.el.querySelector('[type="submit"]');
    const actuel = service.seuils[essaye.type];
    clearTimeout(en.minuterie);
    en.demande = null;
    if (CHAMPS_SEUIL.every((n) => (essaye[n] ?? null) === (actuel[n] ?? null))) {
      envoi.disabled = true;
      ecrire(essai, 'Ce sont les seuils actuels du service.');
      return;
    }
    const champs = new URLSearchParams({ type: essaye.type, ...Object.fromEntries(CHAMPS_SEUIL.map((n) => [n, essaye[n] ?? ''])) }).toString();
    if (en.connu?.champs === champs) { envoi.disabled = false; ecrire(essai, en.connu.texte); return; }
    envoi.disabled = true;
    ecrire(essai, 'Calcul des patients touchés…');
    en.demande = champs;
    en.minuterie = setTimeout(async () => {
      const e = await lireJson(`/api/seuils/service/effet?${champs}`);
      if (reglage !== en || en.demande !== champs) return;   // la saisie a changé entre-temps
      if (!e) { ecrire(essai, 'Patients touchés inconnus : le poste ne répond pas ou refuse ces valeurs.'); return; }
      en.connu = { champs, texte: texteEffet(e) };
      ecrire(essai, en.connu.texte);
      envoi.disabled = false;
    }, 300);
  }

  function texteEffet(e) {
    const gardent = [e.parMaladie && `${patients(e.parMaladie)} ${e.parMaladie > 1 ? 'gardent le seuil de leur' : 'garde le seuil de sa'} maladie`,
      e.parReglage && `${patients(e.parReglage)} ${e.parReglage > 1 ? 'gardent leur' : 'garde son'} réglage personnel`].filter(Boolean).join(', ');
    return `${e.touches ? patients(e.touches) : 'Aucun patient'} sur ${e.patients} ${e.touches > 1 ? 'changent' : 'change'} de seuil.`
        + (gardent ? ` ${gardent}.` : '')
        + ` Valeurs hors plage : ${patients(e.horsPlageApres)} avec ces seuils, ${e.horsPlageAvant} aujourd'hui.`;
  }

  /** N'écrit que si le texte change : un lecteur d'écran ne relit pas la même phrase à chaque mesure. */
  function ecrire(el, texte) { if (el.textContent !== texte) el.textContent = texte; }

  function montrerErreurReglage(texte) {
    const e = reglage.el.querySelector('.reglage-erreur');
    e.hidden = !texte;
    ecrire(e, texte || '');
  }

  async function envoyerReglage(champs) {
    const en = reglage;
    const boutons = [...en.el.querySelectorAll('button')];
    boutons.forEach((b) => { b.disabled = true; });
    let erreur = 'Réglage non enregistré : le poste ne répond pas.';
    try {
      const r = await en.cible.envoyer(en, champs);
      if (!r) return;
      if (r.ok) {
        annoncer('annonce-info', `Seuils enregistrés : ${en.libelle}`);
        if (reglage !== en) return;   // fermé entre-temps
        reglage = null;
        await en.cible.recharger();
        en.cible.afficher();
        focusRegler(en.cible, en.type);
        return;
      }
      erreur = (await r.json()).erreur || erreur;
      erreur = `${erreur.charAt(0).toUpperCase()}${erreur.slice(1)}.`;
    } catch (e) { console.error('réglage impossible', e); }
    if (reglage !== en) return;
    boutons.forEach((b) => { b.disabled = false; });
    montrerErreurReglage(erreur);
  }

  async function chargerService() {
    recevoirService(await lireJson('/api/seuils/service'));
  }

  /** Seuils du service lus ou changés par un médecin : les patients non identifiés les suivent aussi. */
  function recevoirService(s) {
    if (s) { service = s; seuils = s.seuils; }
    for (const c of chambres.values()) for (const p of c.parametres.values()) majPlage(p);
    majSeuilsService();
  }

  function recevoirAcquittement(q) {
    acquittees.set(q.alerteId, { par: q.par, a: q.a });
    const a = alertes.get(q.alerteId);
    if (a) { const c = chambres.get(a.chambre); if (c) majEtatCarte(c); }
    majAlertesGlobales();
  }

  /**
   * Photo des dernières valeurs de chaque patient (tenue en mémoire par le serveur) : la tension et la température,
   * mesurées toutes les 30 s ou chaque minute, s'affichent dès l'ouverture au lieu d'attendre leur prochaine mesure.
   */
  async function chargerDernieres() {
    const liste = await lireJson('/api/dernieres');
    if (!liste) return;
    for (const m of liste) {
      const c = carte(m.chambre, m.patientId, m.appareilId);
      const p = parametre(c, m.type, m.libelle, m.unite);
      if (!p.points.some((x) => x.t === m.horodatage)) {
        p.points.push({ t: m.horodatage, v: m.valeur });
        p.points.sort((a, b) => a.t - b.t);
      }
      c.derniereHorodatage = Math.max(c.derniereHorodatage || 0, m.horodatage);
      c.derniere = Math.max(c.derniere, m.horodatage);
      cartesSales.add(c);
    }
  }

  // ------------------------------------------------------------------ séjours (admissions et sorties du SIH)
  async function chargerSejours() {
    const liste = await lireJson('/api/sejours');
    if (!liste) return;
    sejours.clear();
    for (const s of liste) recevoirSejour(s);
    majExceptions();
  }

  /** Admission (ou mise à jour) : la carte du lit prend l'identité et les seuils du patient. */
  function recevoirSejour(s) {
    sejours.set(s.patientId, s);
    noterService(s.chambre, s.unite);
    for (const c of [...chambres.values()]) if (c.patientId === s.patientId && c.chambre !== s.chambre) deplacerCarte(c, s);
    for (const c of chambres.values()) {
      if (c.patientId === s.patientId || (c.chambre === s.chambre && !sejours.has(c.patientId))) {
        if (c.chambre === s.chambre) carte(c.chambre, s.patientId, s.appareilId);
        majIdentite(c);
        for (const p of c.parametres.values()) majPlage(p);
        planifierRedessin(c.chambre);
      }
    }
    if (detail.chambre === s.chambre) { majDossier(); majPlagesDetail(); majSeuils(); planifierRedessin('detail'); }
  }

  /** Transfert : la carte quitte l'ancienne chambre, ses courbes suivent le patient dans la nouvelle. */
  function deplacerCarte(c, s) {
    const ouverte = detail.chambre === c.chambre;
    if (ouverte) fermerDetail();
    retirerCarte(c);
    const n = carte(s.chambre, s.patientId, s.appareilId);
    for (const p of c.parametres.values()) {
      if (p.points.length) parametre(n, p.type, p.libelle, p.unite).points = p.points;
    }
    n.derniere = c.derniere;
    n.derniereHorodatage = c.derniereHorodatage;
    n.historiqueCharge = c.historiqueCharge;
    annoncer('annonce-info', `Transfert : ${lieu(c.chambre)} vers ${lieu(s.chambre)}.`);
    cartesSales.add(n);
    if (ouverte) ouvrirDetail(s.chambre);
  }

  function retirerCarte(c) {
    observateur?.unobserve(c.el);
    c.el.remove();
    chambres.delete(c.chambre);
    cartesSales.delete(c);
  }

  /** Sortie : la carte disparaît (le lit est vide), ses alertes ont été closes par le serveur. */
  function recevoirSortie(o) {
    sejours.delete(o.patientId);
    const c = chambres.get(o.chambre);
    if (c && c.patientId === o.patientId) {
      if (detail.chambre === c.chambre) fermerDetail();
      retirerCarte(c);
      $('vide').hidden = chambres.size > 0;
      annoncer('annonce-info', `Chambre ${o.chambre} : sortie du patient (${o.motifLibelle}).`);
      majAlertesGlobales();
    }
  }

  /** Dossier du patient dans la vue détail : identité, séjour, antécédents, personne à prévenir. */
  function majDossier() {
    const c = chambres.get(detail.chambre);
    const zone = $('detail-dossier');
    if (!c || !zone) return;
    const s = sejours.get(c.patientId);
    if (!s) {
      $('detail-titre').textContent = 'Patient non identifié';
      $('detail-appareil').textContent = `IPP ${c.patientId || '—'} · appareil ${c.appareilId || '—'} · aucune admission reçue du SIH`;
      zone.hidden = true;
      return;
    }
    zone.hidden = false;
    $('detail-titre').textContent = `${s.nom.toLocaleUpperCase('fr-FR')} ${s.prenom}`;
    const ne = s.sexe === 'F' ? 'Née' : 'Né';
    $('detail-appareil').textContent = `${ne} le ${fmtJour.format(new Date(s.naissance))} (${s.age} ans) · IPP ${s.patientId} · appareil ${c.appareilId || s.appareilId || '—'}`;
    const jours = Math.floor((Date.now() - s.admission) / 86400000);
    const lignes = [
      ['Motif', s.motif, s.seuilsAdaptes ? 'Seuils d\'alerte adaptés à cette pathologie' : null],
      ['Séjour', `J${jours} · admis le ${fmtDateHeure.format(s.admission)} (${s.modeEntree || '—'})`],
      ['Sortie prévue', s.sortiePrevue ? fmtDateHeure.format(s.sortiePrevue) : '—'],
      ['Médecin', `${s.medecin || '—'} · ${s.specialite}`],
      ['Allergies', s.allergies, s.allergies && s.allergies !== 'Aucune connue' ? 'allergie' : null],
      ['Antécédents', s.antecedents],
      ['Traitement', s.traitement],
      ['Mensurations', `${s.tailleCm} cm · ${nombre(s.poidsKg, 1)} kg · groupe ${s.groupeSanguin}`],
      ['Personne à prévenir', `${s.personnePrevenir} (${s.lienPrevenir}) · ${s.telephonePrevenir}`],
      ['Médecin traitant', s.medecinTraitant],
      ['Adresse', `${s.adresse} · ${s.telephone}`],
      ['Sécurité sociale', s.nir ? s.nir.replace(/^(\d)(\d{2})(\d{2})(\d{2})(\d{3})(\d{3})(\d{2})$/, '$1 $2 $3 $4 $5 $6 $7') : '—'],
    ];
    chargerParcours(s);
    $('detail-identite').replaceChildren(...lignes.map(([dt, dd, note]) => {
      const div = document.createElement('div');
      const t = document.createElement('dt'); t.textContent = dt;
      const d = document.createElement('dd'); d.textContent = dd || '—';
      if (note === 'allergie') div.className = 'allergie';
      else if (note) { const n = document.createElement('span'); n.className = 'note'; n.textContent = note; d.append(n); }
      div.append(t, d);
      return div;
    }));
  }

  /** Services et chambres successifs, ajoutés au dossier seulement si le patient a changé de place. */
  async function chargerParcours(s) {
    const liste = await lireJson(`/api/sejours/mouvements?sejour=${encodeURIComponent(s.sejour)}`);
    const c = chambres.get(detail.chambre);
    if (!liste || liste.length < 2 || !c || c.patientId !== s.patientId) return;
    $('detail-identite').querySelector('.parcours')?.remove();
    const div = document.createElement('div');
    div.className = 'parcours';
    const t = document.createElement('dt'); t.textContent = 'Parcours';
    const d = document.createElement('dd');
    d.textContent = liste.map((m) => `${nomService(m.unite)} ch. ${m.chambre} (${fmtDateHeure.format(m.debut)})`).join(' → ');
    div.append(t, d);
    $('detail-identite').append(div);
  }

  async function chargerAcquittements() {
    const liste = await lireJson('/api/acquittements');
    if (!liste) return;
    acquittees.clear();
    for (const q of liste) recevoirAcquittement(q);
  }

  async function chargerSession() {
    const s = await lireJson('/api/session');
    const bloc = $('session');
    session = s || {};
    $('detail-exports').hidden = !peut('EXPORTER');
    majSeuils();
    majSeuilsService();
    majAlertesGlobales();
    if (!bloc || !s || !s.identifiant) return;
    $('session-nom').textContent = s.identifiant;
    $('session-role').textContent = { INFIRMIER: 'Infirmier', MEDECIN: 'Médecin' }[s.role] || '';
    bloc.hidden = false;
    $('compte-ouvrir').hidden = false;
  }

  // ------------------------------------------------------------------ long terme : revoir une alerte, bilans (ADR 0018)
  const SVG = 'http://www.w3.org/2000/svg';
  const svgEl = (nom, attrs = {}) => {
    const e = document.createElementNS(SVG, nom);
    for (const [k, v] of Object.entries(attrs)) e.setAttribute(k, v);
    return e;
  };

  /**
   * Petit graphique SVG : bande min–max (bilan) et/ou courbe, plage normale en fond, repère vertical (début d'une
   * alerte). Les valeurs absentes (null) coupent la courbe : un trou reste un trou.
   */
  function graphe({ type, debut, fin, ligne = [], bande = [], seuil = null, repere = null }) {
    const L = 600, H = 150, G = 38, D = 8, Hh = 10, B = 22;
    const svg = svgEl('svg', { viewBox: `0 0 ${L} ${H}`, class: 'graphe', role: 'img' });
    const valeurs = [...ligne.filter((p) => p[1] != null).map((p) => p[1]), ...bande.flatMap((p) => [p[1], p[2]]).filter((v) => v != null)];
    if (seuil) { if (seuil.min != null) valeurs.push(seuil.min); if (seuil.max != null) valeurs.push(seuil.max); }
    if (!valeurs.length) {
      const t = svgEl('text', { x: L / 2, y: H / 2, class: 'graphe-vide', 'text-anchor': 'middle' });
      t.textContent = 'Aucune mesure';
      svg.appendChild(t);
      return svg;
    }
    let vmin = Math.min(...valeurs), vmax = Math.max(...valeurs);
    const marge = Math.max((vmax - vmin) * 0.08, 1);
    vmin -= marge; vmax += marge;
    const x = (t) => G + ((t - debut) / Math.max(1, fin - debut)) * (L - G - D);
    const y = (v) => Hh + (1 - (v - vmin) / (vmax - vmin)) * (H - Hh - B);
    if (seuil && seuil.min != null && seuil.max != null) {
      svg.appendChild(svgEl('rect', { x: G, y: y(Math.min(seuil.max, vmax)), width: L - G - D,
        height: Math.max(0, y(Math.max(seuil.min, vmin)) - y(Math.min(seuil.max, vmax))), class: 'graphe-zone' }));
    }
    for (const v of [vmin + marge, vmax - marge]) {
      const t = svgEl('text', { x: G - 6, y: y(v) + 4, class: 'graphe-axe', 'text-anchor': 'end' });
      t.textContent = nombre(v, infoType(type).dec);
      svg.appendChild(t);
    }
    for (const [t, ancre] of [[debut, 'start'], [fin, 'end']]) {
      const e = svgEl('text', { x: x(t), y: H - 6, class: 'graphe-axe', 'text-anchor': ancre });
      e.textContent = fin - debut > 36 * 3600e3 ? fmtDateHeure.format(t) : fmtHeureCourte.format(t);
      svg.appendChild(e);
    }
    const couleur = couleurType(type);
    // Bande min–max : un polygone par suite de points présents.
    let suite = [];
    const fermer = () => {
      if (suite.length) {
        const haut = suite.map((p) => `${x(p[0]).toFixed(1)},${y(p[2]).toFixed(1)}`);
        const bas = suite.slice().reverse().map((p) => `${x(p[0]).toFixed(1)},${y(p[1]).toFixed(1)}`);
        svg.appendChild(svgEl('polygon', { points: [...haut, ...bas].join(' '), fill: couleur, 'fill-opacity': '0.22' }));
      }
      suite = [];
    };
    for (const p of bande) { if (p[1] == null) fermer(); else suite.push(p); }
    fermer();
    let d = '';
    let leve = true;
    for (const [t, v] of ligne) {
      if (v == null) { leve = true; continue; }
      d += `${leve ? 'M' : 'L'}${x(t).toFixed(1)},${y(v).toFixed(1)}`;
      leve = false;
    }
    if (d) svg.appendChild(svgEl('path', { d, fill: 'none', stroke: couleur, 'stroke-width': '1.6' }));
    if (repere != null) {
      svg.appendChild(svgEl('line', { x1: x(repere), x2: x(repere), y1: Hh, y2: H - B, class: 'graphe-repere' }));
    }
    return svg;
  }

  function blocGraphe(titre, detailTexte, svg) {
    const f = document.createElement('figure');
    f.className = 'bilan-graphe';
    const c = document.createElement('figcaption');
    const t = document.createElement('span'); t.textContent = titre;
    const n = document.createElement('span'); n.className = 'bilan-chiffres'; n.textContent = detailTexte;
    c.append(t, n);
    f.append(c, svg);
    return f;
  }

  async function revoirAlerte(id) {
    const r = await lireJson(`/api/alertes/contexte?id=${encodeURIComponent(id)}`);
    if (!r) return;
    const a = r.alerte;
    const debutAlerte = instantMs(a.debut);
    $('revoir-surtitre').textContent = `Chambre ${a.chambre} · ${nomCourt(a.patientId)}`;
    $('revoir-titre').textContent = `${a.libelle} · ${libelleNiveau(a)} · ${valeurAffichee(a.valeurDeclenchement, a.type)} ${a.unite || ''}`;
    $('revoir-note').textContent = `Début ${fmtDateHeure.format(debutAlerte)} · mesures de 5 min avant à 5 min après`
      + (r.garde ? ' (gardées avec l’alerte)' : ' (encore dans le détail récent)');
    const parType = new Map();
    for (const m of r.mesures) {
      if (!parType.has(m.type)) parType.set(m.type, []);
      parType.get(m.type).push([instantMs(m.horodatage), m.valeur]);
    }
    const types = [...parType.keys()].sort((x, y) => infoType(x).ordre - infoType(y).ordre);
    const debut = debutAlerte - 5 * 60e3, fin = debutAlerte + 5 * 60e3;
    $('revoir-graphes').replaceChildren(...(types.length ? types.map((t) => {
      const pts = parType.get(t);
      const vals = pts.map((p) => p[1]);
      return blocGraphe(libelleType(t), `min ${valeurAffichee(Math.min(...vals), t)} · max ${valeurAffichee(Math.max(...vals), t)}`,
        graphe({ type: t, debut, fin, ligne: pts, seuil: seuilDe(a.patientId, t), repere: debutAlerte }));
    }) : [Object.assign(document.createElement('p'), { className: 'vide', textContent: 'Aucune mesure autour de cette alerte (appareil muet ou débranché).' })]));
    $('revoir').showModal();
  }

  function libelleType(t) {
    return { FREQUENCE_CARDIAQUE: 'Fréquence cardiaque', SATURATION_OXYGENE: 'Saturation en oxygène',
      PRESSION_SYSTOLIQUE: 'Pression artérielle systolique', PRESSION_DIASTOLIQUE: 'Pression artérielle diastolique',
      FREQUENCE_RESPIRATOIRE: 'Fréquence respiratoire', TEMPERATURE: 'Température' }[t] || t;
  }

  async function chargerDossiers() {
    $('bilan').hidden = true;
    $('dossiers-liste').hidden = false;
    const liste = (await lireJson('/api/sejours/termines?nombre=100')) || [];
    $('dossiers-corps').replaceChildren(...liste.map((s) => {
      const tr = document.createElement('tr');
      tr.tabIndex = 0;
      tr.dataset.service = s.unite || '';
      const sortie = instantMs(s.sortie), admission = instantMs(s.admission);
      for (const [texte, classe] of [[fmtDateHeure.format(sortie), 'heure'], [plusieursServices() ? `${s.chambre} ${serviceCourt(s.unite)}` : s.chambre, ''],
        [`${s.nom} ${s.prenom} · ${s.age} ans`, ''], [s.pathologieLibelle || s.motif, ''],
        [duree(sortie - admission), 'num'], [s.motifSortieLibelle || '—', s.motifSortie === 'DECES' ? 'issue-deces' : '']]) {
        const td = document.createElement('td');
        if (classe) td.className = classe;
        td.textContent = texte;
        tr.appendChild(td);
      }
      tr.addEventListener('click', () => ouvrirBilan(s.sejour));
      tr.addEventListener('keydown', (e) => { if (e.key === 'Enter') ouvrirBilan(s.sejour); });
      return tr;
    }));
    chercherSortis();
  }

  async function ouvrirBilan(id) {
    const r = await lireJson(`/api/sejours/bilan?sejour=${encodeURIComponent(id)}`);
    if (!r) return;
    const s = r.sejour;
    $('dossiers-liste').hidden = true;
    $('bilan').hidden = false;
    $('bilan-pdf').hidden = !peut('EXPORTER');
    $('bilan-pdf').href = urlBilanPdf(s.sejour);
    const admission = instantMs(s.admission), sortie = instantMs(s.sortie);
    $('bilan-titre').textContent = `${s.nom} ${s.prenom}`;
    $('bilan-sous-titre').textContent = `${s.age} ans · ${s.sexe === 'F' ? 'femme' : 'homme'} · chambre ${s.chambre} · `
      + `${fmtDateHeure.format(admission)} → ${fmtDateHeure.format(sortie)} (${duree(sortie - admission)}) · ${s.motifSortieLibelle}`;
    const dl = $('bilan-identite');
    dl.replaceChildren();
    for (const [k, v] of [['Motif', s.motif], ['Pathologie', s.pathologieLibelle], ['Médecin', s.medecin],
      ['Entrée', s.modeEntree], ['Allergies', s.allergies], ['Antécédents', s.antecedents], ['IPP', s.patientId]]) {
      const dt = document.createElement('dt'); dt.textContent = k;
      const dd = document.createElement('dd'); dd.textContent = v || '—';
      const div = document.createElement('div'); div.append(dt, dd); dl.append(div);
    }
    $('bilan-attente').hidden = r.parametres.length > 0;
    const params = r.parametres.slice().sort((x, y) => infoType(x.type).ordre - infoType(y.type).ordre);
    $('bilan-graphes').replaceChildren(...params.map((p) => {
      const t0 = instantMs(p.debut), pas = p.pasSecondes * 1000;
      const bande = p.points.map((v, i) => [t0 + i * pas + pas / 2, v && v[0], v && v[1]]);
      const ligne = p.points.map((v, i) => [t0 + i * pas + pas / 2, v && v[2]]);
      const seuil = s.seuils && s.seuils[p.type];
      const pasTexte = pas >= 3600e3 ? `${pas / 3600e3} h` : `${pas / 60e3} min`;
      return blocGraphe(libelleType(p.type),
        `moy. ${valeurAffichee(p.moyenne, p.type)} · min ${valeurAffichee(p.min, p.type)} · max ${valeurAffichee(p.max, p.type)} ${p.unite} · un point toutes les ${pasTexte}`,
        graphe({ type: p.type, debut: admission, fin: sortie, ligne, bande, seuil }));
    }));
    const ul = $('bilan-alertes');
    ul.replaceChildren(...(r.alertes.length ? r.alertes.map((a) => {
      const li = document.createElement('li');
      const t = document.createElement('span');
      t.textContent = `${fmtDateHeure.format(instantMs(a.debut))} · ${a.libelle} · ${libelleNiveau(a)} · ${valeurAffichee(a.valeurDeclenchement, a.type)} ${a.unite || ''}`
        + (a.fin ? ` · ${duree(instantMs(a.fin) - instantMs(a.debut))}` : '');
      const b = document.createElement('button');
      b.type = 'button'; b.className = 'bouton-lien'; b.textContent = 'Revoir';
      b.addEventListener('click', () => revoirAlerte(a.id));
      li.append(t, b);
      return li;
    }) : [Object.assign(document.createElement('li'), { textContent: 'Aucune alerte pendant le séjour.' })]));
  }

  // ------------------------------------------------------------------ navigation
  const TITRES_VUES = { ensemble: 'Patients', journal: 'Journal des alertes', dossiers: 'Patients sortis', moniteurs: 'Moniteurs', 'seuils-service': 'Seuils du service' };

  function changerVue(nouvelle) {
    vue = TITRES_VUES[nouvelle] ? nouvelle : 'ensemble';
    $('vue-ensemble').hidden = vue !== 'ensemble';
    $('vue-journal').hidden = vue !== 'journal';
    $('vue-dossiers').hidden = vue !== 'dossiers';
    $('vue-seuils-service').hidden = vue !== 'seuils-service';
    $('vue-moniteurs').hidden = vue !== 'moniteurs';
    MedmonMoniteurs.montrer(vue === 'moniteurs');
    if (vue === 'seuils-service') majSeuilsService();
    $('filtres').hidden = vue !== 'ensemble';
    $('filtres-service').hidden = vue === 'seuils-service' || !plusieursServices();
    $('filtres-journal').hidden = vue !== 'journal';
    $('recherche-bloc').hidden = vue !== 'dossiers';
    ouvrirCompte(false);
    $('titre-vue').textContent = TITRES_VUES[vue];
    if (vue === 'dossiers') chargerDossiers();
    for (const a of document.querySelectorAll('.menu a')) {
      if (a.dataset.vue === vue) a.setAttribute('aria-current', 'page'); else a.removeAttribute('aria-current');
    }
    if (vue === 'journal') majJournal();
  }

  /** Sur un téléphone, le compte et la déconnexion s'ouvrent au-dessus de la barre du bas. */
  function ouvrirCompte(ouvert) {
    $('session').classList.toggle('ouvert', ouvert);
    $('compte-ouvrir').setAttribute('aria-expanded', String(ouvert));
  }

  function chercherSortis() {
    const mots = $('recherche').value.trim().toLocaleLowerCase('fr-FR').split(/\s+/);
    const lignes = [...$('dossiers-corps').children];
    for (const tr of lignes) {
      const texte = tr.textContent.toLocaleLowerCase('fr-FR');
      tr.hidden = !dansService(tr.dataset.service) || !mots.every((m) => texte.includes(m));
    }
    $('dossiers-vide').hidden = lignes.some((tr) => !tr.hidden);
    $('dossiers-vide').textContent = lignes.length ? 'Aucun patient sorti ne correspond.' : 'Aucun patient sorti pour l\'instant.';
  }

  function changerFiltre(f) {
    filtre = f;
    for (const b of document.querySelectorAll('#filtres button')) b.setAttribute('aria-pressed', String(b.dataset.filtre === f));
    for (const c of chambres.values()) appliquerFiltre(c);
    const visibles = [...chambres.values()].filter((c) => !c.el.hidden).length;
    $('filtre-vide').hidden = visibles > 0 || chambres.size === 0;
  }

  // ------------------------------------------------------------------ réseau
  async function lireJson(url) {
    try {
      const rep = await fetch(url, { cache: 'no-store' });
      if (rep.status === 401) { location.href = '/connexion.html'; return null; }   // session expirée
      return rep.ok ? await rep.json() : null;
    } catch (e) {
      console.warn('requête impossible', url, e);
      return null;
    }
  }

  /** Photo serveur des alertes (24 h) : resynchronise après chargement ou reconnexion. */
  async function chargerAlertes() {
    recuesPendantChargement = new Set();
    try {
      const liste = await lireJson('/api/alertes/recentes?heures=24');
      if (!liste) return;
      const ids = new Set(liste.map(cleAlerte));
      for (const [id, a] of [...alertes]) {
        if (!ids.has(id) && !recuesPendantChargement.has(id) && a.fin == null) { alertes.delete(id); invaliderActives(); }
      }
      for (const a of liste) recevoirAlerte(a, false);
      for (const c of chambres.values()) majEtatCarte(c);
      majAlertesGlobales();
    } finally {
      recuesPendantChargement = null;
    }
  }

  /**
   * Photo complète de l'état : tout part en même temps (P-02). Avant, les requêtes s'enchaînaient
   * (seuils → flux temps réel → séjours → dernières valeurs → historiques) : 4 à 5 allers-retours avant
   * d'identifier les patients. Les séjours passent avant les courbes pour que chaque carte naisse identifiée.
   */
  function chargerPhoto() {
    const sejoursCharges = chargerSejours();
    return Promise.all([
      chargerService(), chargerAlertes(), chargerAcquittements(), chargerEscalades(), MedmonMoniteurs.chargerRefus(),
      sejoursCharges.then(() => Promise.all([chargerDernieres(), chargerRecentes()])),
    ]);
  }

  let premiereOuverture = true;
  let source = null;
  let delai = 1000;
  let minuterie = null;

  function etatConnexion(classe, texte) {
    const el = $('connexion');
    el.className = `connexion ${classe}`;
    el.querySelector('.texte').textContent = texte;
  }

  function connecter() {
    clearTimeout(minuterie);
    if (source) source.close();
    etatConnexion('attente', 'Connexion…');
    source = new EventSource('/events');
    source.addEventListener('open', () => {
      delai = 1000;
      etatConnexion('ok', 'Temps réel');
      // Le premier chargement est déjà parti avec la page (demarrer) ; après une coupure, on resynchronise.
      if (premiereOuverture) {
        premiereOuverture = false;
        // Une alerte levée entre la photo et l'ouverture du flux ne serait dans aucun des deux : on relit
        // l'état des alertes une fois le flux ouvert, après la photo (chargerAlertes ne se chevauche pas).
        photoInitiale.finally(() => { chargerSejours(); chargerAlertes(); chargerAcquittements(); chargerEscalades(); });
        return;
      }
      chargerPhoto();
    });
    source.addEventListener('mesure', (e) => lire(e, recevoirMesure));
    // Mesures regroupées par le serveur (une cinquantaine de ms) : un seul événement pour toutes.
    source.addEventListener('mesures', (e) => lire(e, (liste) => { for (const m of liste) recevoirMesure(m); }));
    source.addEventListener('alerte', (e) => lire(e, (a) => recevoirAlerte(a, true)));
    source.addEventListener('acquittement', (e) => lire(e, recevoirAcquittement));
    source.addEventListener('escalade', (e) => lire(e, recevoirEscalade));
    source.addEventListener('sejour', (e) => lire(e, recevoirSejour));
    // Seuils du service changés : un seul événement, puis chaque écran relit les seuils de ses patients.
    source.addEventListener('seuils', (e) => lire(e, (s) => { recevoirService(s); chargerSejours(); }));
    source.addEventListener('sortie', (e) => lire(e, recevoirSortie));
    source.addEventListener('lits', (e) => lire(e, MedmonMoniteurs.recevoirRefus));
    source.addEventListener('error', () => {
      if (source.readyState === EventSource.CLOSED) {
        etatConnexion('perdue', 'Connexion perdue');
        // Le poste a redémarré ou la session a expiré : l'écran resterait figé, sans alarme. lireJson renvoie à la connexion.
        lireJson('/api/session');
        minuterie = setTimeout(connecter, delai);
        delai = Math.min(delai * 2, RECONNEXION_MAX_MS);
      } else {
        etatConnexion('attente', 'Reconnexion…');
      }
    });
  }

  function lire(evenement, traiter) {
    try { traiter(JSON.parse(evenement.data)); } catch (e) { console.error('événement illisible', e, evenement.data); }
  }

  // ------------------------------------------------------------------ horloge (1 s)
  function tic() {
    const maintenant = new Date();
    $('horloge').textContent = fmtHeure.format(maintenant);
    $('date-jour').textContent = fmtDate.format(maintenant);
    for (const c of chambres.values()) majEtatCarte(c);
    for (const el of document.querySelectorAll('#liste-alertes .duree')) el.textContent = duree(Date.now() - Number(el.dataset.debut));
    majAppelMedecin();
    if (urgence) majUrgence([urgence]);
    majIndicateurs();
    if (detail.chambre) { majDetailAlertes(); }
    if (vue === 'journal') majJournal();
  }

  // ------------------------------------------------------------------ démarrage
  for (const a of document.querySelectorAll('.menu a')) {
    a.addEventListener('click', () => changerVue(a.dataset.vue));
  }
  window.addEventListener('hashchange', () => changerVue(location.hash.slice(1)));
  for (const b of document.querySelectorAll('#filtres button')) b.addEventListener('click', () => changerFiltre(b.dataset.filtre));
  for (const b of document.querySelectorAll('#detail-plages button')) {
    b.addEventListener('click', () => {
      detail.minutes = Number(b.dataset.minutes);
      for (const x of document.querySelectorAll('#detail-plages button')) x.setAttribute('aria-pressed', String(x === b));
      chargerSeriesDetail();
    });
  }
  for (const b of document.querySelectorAll('#filtres-journal button')) {
    b.addEventListener('click', () => {
      filtreJournal = b.dataset.journal;
      for (const x of document.querySelectorAll('#filtres-journal button')) x.setAttribute('aria-pressed', String(x === b));
      majJournal();
    });
  }
  $('recherche').addEventListener('input', () => { if (!$('bilan').hidden) chargerDossiers(); else chercherSortis(); });
  $('compte-ouvrir').addEventListener('click', () => ouvrirCompte(!$('session').classList.contains('ouvert')));
  $('urgence-ouvrir').addEventListener('click', () => { if (urgence) ouvrirDetail(urgence.chambre); });
  // Une alerte plus urgente peut prendre la place entre l'appui et le relâchement : on acquitte celle qui a été visée.
  let visee = null;
  $('urgence-acquitter').addEventListener('pointerdown', () => { visee = urgence; });
  $('urgence-acquitter').addEventListener('click', () => {
    const a = visee || urgence;
    visee = null;
    if (a) acquitter([a], a.chambre);
  });
  $('aller-seuils').addEventListener('click', () => $('seuils').scrollIntoView());
  $('detail-fermer').addEventListener('click', fermerDetail);
  $('revoir-fermer').addEventListener('click', () => $('revoir').close());
  $('revoir').addEventListener('click', (e) => { if (e.target === $('revoir')) $('revoir').close(); });
  $('bilan-retour').addEventListener('click', chargerDossiers);
  $('voile').addEventListener('click', fermerDetail);
  $('detail-acquitter').addEventListener('click', acquitterDetail);
  document.addEventListener('keydown', (e) => { if (e.key === 'Escape') fermerDetail(); });
  window.addEventListener('resize', () => planifierRedessin('detail'));

  $('bandeau-plus').addEventListener('click', () => { bandeauDeplie = !bandeauDeplie; majBandeau(); });
  $('appel-ouvrir').addEventListener('click', (e) => ouvrirDetail(e.currentTarget.dataset.chambre));

  // La navigation latérale commence sous l'en-tête, dont la hauteur change quand la barre d'alerte apparaît.
  if ('ResizeObserver' in window) {
    const haut = document.querySelector('.haut');
    new ResizeObserver(() => document.documentElement.style.setProperty('--haut', `${haut.offsetHeight}px`)).observe(haut);
  }

  MedmonMoniteurs.brancher({ lireJson, poster, annoncer, dansService, noterService,
    suffixeService: (code) => (plusieursServices() && code ? ` ${serviceCourt(code)}` : ''),
    lieuLong: (r) => `${plusieursServices() ? `${nomService(r.unite)}, chambre` : 'Chambre'} ${r.chambre}` });
  changerVue(location.hash.slice(1));
  tic();
  setInterval(tic, 1000);
  setInterval(() => { if (detail.chambre && !document.hidden) chargerLiaison(); }, 5000);
  requestAnimationFrame(boucleRendu);
  chargerSession();
  // Flux temps réel et photo de l'état en parallèle, sans s'attendre.
  const photoInitiale = chargerPhoto();
  photoInitiale.finally(() => MedmonMoniteurs.charger());   // service des lits vides
  photoInitiale.finally(() => majSon(true));   // l'état trouvé en arrivant ; ensuite, toute nouvelle alerte sonne
  connecter();
})();
