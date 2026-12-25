// Régie de la simulation : JS vanilla, sans dépendance. Tout ce que fait un bouton est une ligne du langage de
// scénario envoyée à POST /api/executer : les boutons, la bibliothèque et l'éditeur passent par le même chemin.
(() => {
  'use strict';

  const PARAMS = {
    FREQUENCE_CARDIAQUE:    { code: 'FC',   nom: 'Fréquence cardiaque', unite: 'bpm',  min: 0,  max: 220, pas: 1 },
    SATURATION_OXYGENE:     { code: 'SPO2', nom: 'Saturation O₂',       unite: '%',    min: 50, max: 100, pas: 0.5 },
    PRESSION_SYSTOLIQUE:    { code: 'PAS',  nom: 'PA systolique',       unite: 'mmHg', min: 30, max: 260, pas: 1 },
    PRESSION_DIASTOLIQUE:   { code: 'PAD',  nom: 'PA diastolique',      unite: 'mmHg', min: 10, max: 160, pas: 1 },
    FREQUENCE_RESPIRATOIRE: { code: 'FR',   nom: 'Fréq. respiratoire',  unite: '/min', min: 0,  max: 60,  pas: 1 },
    TEMPERATURE:            { code: 'TEMP', nom: 'Température',         unite: '°C',   min: 30, max: 43,  pas: 0.1 },
  };
  /** Seuils du patient (selon sa pathologie), envoyés par le simulateur : la même plage que sur le poste. */
  function textePlage(def, seuil) {
    if (!seuil) return def.code;
    const f = (v) => String(v).replace('.', ',');
    const plage = seuil.max >= 100 && def.code === 'SPO2' ? `≥ ${f(seuil.min)}` : `${f(seuil.min)} – ${f(seuil.max)}`;
    const critiques = [seuil.critiqueMin == null ? null : `< ${f(seuil.critiqueMin)}`,
      seuil.critiqueMax == null ? null : `> ${f(seuil.critiqueMax)}`].filter(Boolean).join(' ou ');
    return `${def.code} · normale ${plage} ${def.unite}${critiques ? ` · critique ${critiques}` : ''}`;
  }
  const DUREES = [['0', 'immédiat'], ['10s', 'en 10 s'], ['30s', 'en 30 s'], ['1m', 'en 1 min'], ['3m', 'en 3 min'], ['10m', 'en 10 min']];
  const CATEGORIES = {
    urgence: 'Urgences vitales', degradation: 'Dégradation lente', 'fausse-alerte': 'Fausses alertes',
    panne: 'Pannes et réseau', securite: 'Sécurité', charge: 'Charge', reglage: 'Réglages', personnalise: 'Personnalisé',
  };
  const CLE_STOCKAGE = 'medmon-regie-scenarios';

  const $ = (sel, racine = document) => racine.querySelector(sel);
  const el = (tag, attrs = {}, ...enfants) => {
    const e = document.createElement(tag);
    for (const [k, v] of Object.entries(attrs)) {
      if (k === 'class') e.className = v;
      else if (k === 'text') e.textContent = v;
      else if (k.startsWith('on')) e.addEventListener(k.slice(2), v);
      else if (v !== false && v != null) e.setAttribute(k, v === true ? '' : v);
    }
    for (const c of enfants) if (c != null) e.append(c);
    return e;
  };
  const fmt = (v, pas) => v == null ? '—' : (pas < 1 ? Number(v).toFixed(1) : Math.round(v)).toString();
  const heure = (t) => new Date(t).toLocaleTimeString('fr-FR', { hour: '2-digit', minute: '2-digit', second: '2-digit' });
  const duree = (ms) => {
    const s = Math.round(ms / 1000);
    if (s < 60) return s + ' s';
    const m = Math.floor(s / 60), r = s % 60;
    return m + ' min' + (r ? ' ' + r + ' s' : '');
  };

  const etat = { patients: [], focus: null, selection: new Set(), journalN: 0, scenarios: [], filtre: 'tous', executions: [] };

  // ------------------------------------------------------------------ réseau

  async function poster(url, donnees) {
    const corps = new URLSearchParams(donnees);
    const r = await fetch(url, { method: 'POST', body: corps, headers: { 'X-Medmon-Action': '1' }, credentials: 'same-origin' });
    if (r.status === 401) { location.href = '/connexion.html'; throw new Error('session expirée'); }
    const json = await r.json().catch(() => ({}));
    if (!r.ok) {
      const e = new Error(json.erreur || ('erreur ' + r.status));
      e.erreurs = json.erreurs;
      throw e;
    }
    return json;
  }

  function cibles() {
    if (etat.selection.size) return [...etat.selection];
    return etat.focus ? [etat.focus] : [];
  }

  async function executer(script, nom, cible) {
    const c = cible || cibles().join(',');
    if (!c) { toast('Choisissez au moins un patient.', true); return null; }
    try {
      const r = await poster('/api/executer', { script, cibles: c, nom: nom || 'commande' });
      toast(`« ${r.titre} » lancé sur ${r.patients} patient${r.patients > 1 ? 's' : ''}`);
      rafraichir();
      return r;
    } catch (e) {
      toast(e.erreurs ? e.erreurs.join(' · ') : e.message, true);
      return null;
    }
  }

  let delaiToast;
  function toast(texte, erreur = false) {
    const t = $('#toast');
    t.textContent = texte;
    t.className = 'toast' + (erreur ? ' erreur' : '');
    t.hidden = false;
    clearTimeout(delaiToast);
    delaiToast = setTimeout(() => { t.hidden = true; }, erreur ? 6000 : 2500);
  }

  // ------------------------------------------------------------------ état (sondage chaque seconde)

  async function rafraichir() {
    try {
      const r = await fetch('/api/etat?journal=' + etat.journalN, { credentials: 'same-origin' });
      if (r.status === 401) { location.href = '/connexion.html'; return; }
      const d = await r.json();
      etat.patients = d.patients;
      etat.executions = d.executions;
      etat.hopital = !!d.hopital;
      dessinerAmbiance(d.anomalies);
      if (!etat.focus && d.patients.length) choisirFocus(d.patients[0].appareil);
      $('#utilisateur').textContent = d.utilisateur ? '👤 ' + d.utilisateur : '';
      dessinerEtatGlobal();
      dessinerPatients();
      dessinerParametres();
      dessinerCible();
      dessinerExecutions();
      ajouterJournal(d.journal);
    } catch (e) {
      $('#etat-global').textContent = 'Simulateur injoignable…';
    }
  }

  /** Fréquence des épisodes spontanés de toute l'unité ; une valeur venue de la configuration est ajoutée à la liste. */
  function dessinerAmbiance(p) {
    $('#bloc-ambiance').hidden = p == null;
    const choix = $('#ambiance');
    if (p == null || document.activeElement === choix) return;
    if (![...choix.options].some((o) => Number(o.value) === p)) {
      choix.add(el('option', { value: String(p), text: `Configuration (${String(p).replace('.', ',')})` }));
    }
    choix.value = [...choix.options].find((o) => Number(o.value) === p).value;
  }

  function dessinerEtatGlobal() {
    const n = etat.patients.length;
    const connectes = etat.patients.filter((p) => p.connecte).length;
    const pilotes = etat.patients.filter((p) => p.parametres.some((x) => x.pilote)).length;
    const enCours = etat.executions.filter((e) => e.etat === 'EN_COURS').length;
    const g = $('#etat-global');
    g.replaceChildren(
      el('span', {}, el('b', { text: `${connectes}/${n}` }), ' connectés'),
      el('span', {}, el('b', { text: String(pilotes) }), ' pilotés'),
      el('span', {}, el('b', { text: String(enCours) }), ' scénario' + (enCours > 1 ? 's' : '') + ' en cours'));
  }

  // ------------------------------------------------------------------ patients

  const cartes = new Map();

  function badgesPatient(p) {
    const b = [];
    const enScenario = etat.executions.some((e) => e.etat === 'EN_COURS' && e.cibles.includes(p.appareil));
    if (enScenario) b.push(['scénario', 'en-scenario']);
    if (!p.connecte && !p.enVeille) b.push([p.reseauCoupe ? 'réseau coupé' : 'déconnecté', 'alerte']);
    if (p.silencieux) b.push(['figé', 'alerte']);
    if (p.decalageHorlogeMs) b.push(['horloge ' + (p.decalageHorlogeMs > 0 ? '+' : '−') + duree(Math.abs(p.decalageHorlogeMs)), 'attention']);
    const coupes = p.parametres.filter((x) => x.coupe).length;
    if (coupes) b.push([coupes + ' capteur' + (coupes > 1 ? 's' : '') + ' débranché' + (coupes > 1 ? 's' : ''), 'attention']);
    return b;
  }

  function dessinerPatients() {
    const liste = $('#liste-patients');
    for (const p of etat.patients) {
      let c = cartes.get(p.appareil);
      if (!c) {
        const coche = el('input', { type: 'checkbox', 'aria-label': 'Cibler ' + p.appareil });
        coche.addEventListener('click', (ev) => ev.stopPropagation());
        coche.addEventListener('change', () => {
          if (coche.checked) etat.selection.add(p.appareil); else etat.selection.delete(p.appareil);
          dessinerCible();
        });
        // Hôpital simulé : sortie ou admission tout de suite (démonstration d'un lit qui se libère).
        const bouton = el('button', { type: 'button', class: 'mini-bouton' });
        bouton.addEventListener('click', async (ev) => {
          ev.stopPropagation();
          const enVeille = bouton.dataset.veille === '1';
          let motif = 'RETOUR_DOMICILE';
          if (!enVeille) {
            motif = $('#motif-sortie') ? $('#motif-sortie').value : motif;
          }
          try {
            await poster(enVeille ? '/api/admettre' : '/api/sortie', { appareil: p.appareil, motif });
            toast(enVeille ? 'Admission dans la chambre ' + p.chambre : 'Sortie de la chambre ' + p.chambre);
          } catch (e) {
            toast(e.message, true);
          }
          rafraichir();
        });
        // Transfert vers le premier lit libre du même service : même séjour, autre chambre, autre moniteur.
        const transfert = el('button', { type: 'button', class: 'mini-bouton transfert', text: 'Transférer' });
        transfert.addEventListener('click', async (ev) => {
          ev.stopPropagation();
          const libre = etat.patients.find((x) => x.enVeille && x.unite === p.unite);
          if (!libre) { toast('Aucun lit libre dans ce service : faites d’abord sortir un patient', true); return; }
          try {
            await poster('/api/transferer', { appareil: p.appareil, vers: libre.appareil });
            toast(`Transfert de la chambre ${p.chambre} vers la chambre ${libre.chambre}`);
          } catch (e) {
            toast(e.message, true);
          }
          rafraichir();
        });
        // Transfert vers l'autre service : le serveur choisit un lit libre et prêt.
        const autre = p.unite === 'USC' ? 'REA' : 'USC';
        const service = el('button', { type: 'button', class: 'mini-bouton vers-service', text: autre === 'REA' ? 'En réanimation' : 'Vers l’USC' });
        service.addEventListener('click', async (ev) => {
          ev.stopPropagation();
          try {
            const r = await poster('/api/transferer', { appareil: p.appareil, service: autre });
            toast(`Transfert de la chambre ${p.chambre} vers la chambre ${r.chambre}`);
          } catch (e) {
            toast(e.message, true);
          }
          rafraichir();
        });
        const carte = el('article', { class: 'carte-patient', tabindex: '0' }, coche,
          el('div', {}, el('div', { class: 'carte-tete' }, el('span', { class: 'point' }), el('span', { class: 'nom' }),
            el('span', { class: 'chambre', text: (p.unite ? (p.unite === 'REA' ? 'Réa' : p.unite) + ' ' : '') + 'ch. ' + p.chambre + ' · ' + p.appareil })),
          el('div', { class: 'motif' }), el('div', { class: 'badges' }),
          el('div', { class: 'mini-valeurs' }), bouton, transfert, service));
        carte.addEventListener('click', () => choisirFocus(p.appareil));
        carte.addEventListener('keydown', (ev) => { if (ev.key === 'Enter') choisirFocus(p.appareil); });
        liste.append(carte);
        c = { carte, coche };
        cartes.set(p.appareil, c);
      }
      // Le patient du lit change à chaque séjour : nom et motif relus à chaque rafraîchissement.
      $('.nom', c.carte).textContent = p.enVeille ? 'Lit libre' : (p.nom ? `${p.nom} · ${p.age} ans` : p.appareil);
      $('.motif', c.carte).textContent = p.enVeille
        ? (p.prochain ? 'Prochaine admission vers ' + new Date(p.prochain).toLocaleTimeString('fr-FR', { hour: '2-digit', minute: '2-digit' }) : '')
        : (p.motif || '');
      const bouton = $('.mini-bouton', c.carte);
      bouton.hidden = !etat.hopital;
      bouton.dataset.veille = p.enVeille ? '1' : '0';
      $('.transfert', c.carte).hidden = !etat.hopital || p.enVeille;
      $('.vers-service', c.carte).hidden = !etat.hopital || p.enVeille || !etat.patients.some((x) => x.unite && x.unite !== p.unite);
      bouton.textContent = p.enVeille ? 'Admettre un patient' : 'Faire sortir';
      c.carte.classList.toggle('veille', !!p.enVeille);
      c.coche.checked = etat.selection.has(p.appareil);
      c.carte.classList.toggle('focus', etat.focus === p.appareil);
      $('.point', c.carte).classList.toggle('hors', !p.connecte || p.silencieux);
      $('.badges', c.carte).replaceChildren(...badgesPatient(p).map(([t, k]) => el('span', { class: 'badge ' + k, text: t })));
      $('.mini-valeurs', c.carte).replaceChildren(...p.parametres.map((x) => {
        const def = PARAMS[x.type];
        const cls = 'mini' + (x.coupe ? ' coupe' : x.pilote ? ' pilote' : x.episode !== 'NORMAL' ? ' episode' : '');
        return el('span', { class: cls, title: def.nom }, el('span', { class: 'code', text: x.code }), el('span', { class: 'val', text: fmt(x.valeur, def.pas) }));
      }));
    }
  }

  function choisirFocus(id) {
    if (etat.focus === id) return;
    etat.focus = id;
    lignesParam.clear();
    $('#parametres').replaceChildren();
    dessinerPatients();
    dessinerParametres(true);
    dessinerCible();
  }

  function dessinerCible() {
    const c = cibles();
    const z = $('#cible');
    if (!c.length) { z.textContent = 'Aucun patient ciblé.'; return; }
    const texte = c.length > 6 ? c.length + ' patients' : c.join(', ');
    const affiche = etat.patients.find((p) => p.appareil === etat.focus);
    z.replaceChildren('Les commandes s\'appliquent à ', el('b', { text: texte }),
      etat.selection.size ? ' (sélection)' : ' (patient affiché)',
      affiche?.pathologie ? el('span', { class: 'patient-affiche',
        text: `Affiché : ${affiche.nom}, chambre ${affiche.chambre}, ${affiche.pathologie}` }) : '');
  }

  // ------------------------------------------------------------------ contrôle direct des constantes

  const lignesParam = new Map();

  function dessinerParametres(init = false) {
    const p = etat.patients.find((x) => x.appareil === etat.focus);
    if (!p) return;
    const zone = $('#parametres');
    for (const x of p.parametres) {
      const def = PARAMS[x.type];
      let l = lignesParam.get(x.type);
      if (!l) {
        const curseur = el('input', { type: 'range', min: def.min, max: def.max, step: def.pas, 'aria-label': 'Cible ' + def.nom });
        const nombre = el('input', { type: 'number', min: 0, max: def.max * 2, step: def.pas, 'aria-label': 'Valeur cible ' + def.nom });
        const choixDuree = el('select', { 'aria-label': 'Durée de la transition' }, ...DUREES.map(([v, t]) => el('option', { value: v, text: t })));
        choixDuree.value = '10s';
        curseur.addEventListener('input', () => { nombre.value = curseur.value; });
        nombre.addEventListener('input', () => { curseur.value = nombre.value; });
        const transition = () => choixDuree.value === '0' ? '' : ' en ' + choixDuree.value;
        const appliquer = () => {
          if (nombre.value === '') return;
          executer(`${def.code} ${nombre.value}${transition()}`, `${def.code} → ${nombre.value}`);
        };
        nombre.addEventListener('keydown', (ev) => { if (ev.key === 'Enter') appliquer(); });
        const boutonCoupe = el('button', { type: 'button', class: 'bouton petit' });
        boutonCoupe.addEventListener('click', () => {
          const coupe = boutonCoupe.dataset.coupe === '1';
          executer(`${def.code} ${coupe ? 'retabli' : 'coupe'}`, `${def.code} ${coupe ? 'rebranché' : 'débranché'}`);
        });
        const ligne = el('div', { class: 'param' },
          el('div', { class: 'libelle' }, el('b', { text: def.nom }), el('span', { class: 'plage-param' }),
            el('span', { class: 'plage-adaptee', text: 'seuils adaptés à la pathologie' })),
          el('div', { class: 'actuelle' }),
          el('div', { class: 'reglage' }, curseur, nombre, choixDuree),
          el('div', { class: 'boutons' },
            el('button', { type: 'button', class: 'bouton petit principal', text: 'Appliquer', onclick: appliquer }),
            el('button', { type: 'button', class: 'bouton petit', text: 'Auto', title: 'Rend la main au simulateur',
              onclick: () => executer(`${def.code} auto${transition()}`, `${def.code} auto`) }),
            el('button', { type: 'button', class: 'bouton petit', text: '↑', title: 'Épisode aléatoire haut',
              onclick: () => executer(`${def.code} episode haut`, `épisode ${def.code}`) }),
            el('button', { type: 'button', class: 'bouton petit', text: '↓', title: 'Épisode aléatoire bas',
              onclick: () => executer(`${def.code} episode bas`, `épisode ${def.code}`) }),
            boutonCoupe),
          el('div', { class: 'etat-param' }));
        zone.append(ligne);
        l = { ligne, curseur, nombre, boutonCoupe };
        lignesParam.set(x.type, l);
        init = true;
      }
      if ((init || l.nombre.value === '') && x.valeur != null) { l.nombre.value = fmt(x.valeur, def.pas); l.curseur.value = x.valeur; }
      l.ligne.classList.toggle('pilote', !!x.pilote);
      $('.plage-param', l.ligne).textContent = textePlage(def, x.seuil);
      $('.plage-adaptee', l.ligne).hidden = !x.seuil?.adapte;
      const hors = x.valeur != null && x.seuil && (x.valeur < x.seuil.min || x.valeur > x.seuil.max);
      $('.actuelle', l.ligne).classList.toggle('hors-plage', !!hors);
      l.ligne.classList.toggle('coupe', x.coupe);
      $('.actuelle', l.ligne).replaceChildren(fmt(x.valeur, def.pas), el('small', { text: def.unite }));
      l.boutonCoupe.textContent = x.coupe ? 'Rebrancher' : 'Débrancher';
      l.boutonCoupe.dataset.coupe = x.coupe ? '1' : '0';
      const etatTexte = x.coupe ? 'capteur débranché : rien n\'est envoyé'
        : x.pilote ? (x.cible == null ? 'retour progressif vers l\'automatique' : 'consigne ' + fmt(x.cible, def.pas) + ' ' + def.unite)
        : x.episode !== 'NORMAL' ? 'automatique · épisode ' + (x.episode === 'EPISODE_HAUT' ? 'haut' : 'bas') + ' en cours'
        : 'automatique';
      $('.etat-param', l.ligne).replaceChildren(el('span', { class: x.pilote ? 'c' : '', text: etatTexte }),
        ` · mesuré toutes les ${duree(x.periodeMs)}`);
    }
  }

  // ------------------------------------------------------------------ scénarios

  async function chargerScenarios() {
    const r = await fetch('/api/scenarios', { credentials: 'same-origin' });
    if (!r.ok) return;
    etat.scenarios = await r.json();
    dessinerFiltres();
    dessinerScenarios();
  }

  function dessinerFiltres() {
    const cats = ['tous', ...new Set(etat.scenarios.map((s) => s.categorie))];
    $('#filtres').replaceChildren(...cats.map((c) => el('button', {
      type: 'button', class: 'bouton petit' + (etat.filtre === c ? ' actif' : ''),
      text: c === 'tous' ? `Tous (${etat.scenarios.length})` : `${CATEGORIES[c] || c} (${etat.scenarios.filter((s) => s.categorie === c).length})`,
      onclick: () => { etat.filtre = c; dessinerFiltres(); dessinerScenarios(); },
    })));
  }

  function dessinerScenarios() {
    const liste = etat.scenarios.filter((s) => etat.filtre === 'tous' || s.categorie === etat.filtre);
    $('#liste-scenarios').replaceChildren(...liste.map((s) => el('article', { class: 'scenario' },
      el('div', { class: 'tete' }, el('span', { class: 'cat cat-' + s.categorie, text: CATEGORIES[s.categorie] || s.categorie }),
        el('span', { class: 'duree', text: s.duree ? duree(s.duree) : 'instantané' })),
      el('h4', { text: s.titre }),
      el('p', { text: s.description }),
      s.attendu ? el('div', { class: 'attendu', text: s.attendu }) : null,
      el('div', { class: 'boutons-groupe' },
        el('button', { type: 'button', class: 'bouton petit principal', text: 'Lancer sur la cible',
          onclick: () => lancerScenario(s.id) }),
        el('button', { type: 'button', class: 'bouton petit', text: 'Sur tous',
          onclick: () => lancerScenario(s.id, 'tous') }),
        el('button', { type: 'button', class: 'bouton petit', text: 'Modifier',
          onclick: () => ouvrirDansEditeur(s.titre, s.texte) })))));
  }

  async function lancerScenario(id, cible) {
    const c = cible || cibles().join(',');
    if (!c) { toast('Choisissez au moins un patient.', true); return; }
    try {
      const r = await poster('/api/executer', { scenario: id, cibles: c });
      toast(`« ${r.titre} » lancé sur ${r.patients} patient${r.patients > 1 ? 's' : ''}`);
      rafraichir();
    } catch (e) { toast(e.message, true); }
  }

  // ------------------------------------------------------------------ éditeur

  function ouvrirDansEditeur(nom, texte) {
    $('#nom-scenario').value = nom;
    $('#script').value = texte;
    $('#resultat-verif').replaceChildren();
    changerOnglet('editeur');
    verifier();
  }

  async function verifier() {
    const zone = $('#resultat-verif');
    try {
      const r = await poster('/api/verifier', { script: $('#script').value });
      if (r.ok) {
        zone.className = 'resultat-verif';
        zone.replaceChildren(el('b', { text: `✓ ${r.etapes.length} étape${r.etapes.length > 1 ? 's' : ''} · durée ${duree(r.duree)}` }),
          el('ol', {}, ...r.etapes.slice(0, 60).map((e) => el('li', {}, el('span', { class: 't', text: duree(e.t) }), e.action))));
      } else {
        zone.className = 'resultat-verif erreur';
        zone.replaceChildren(el('b', { text: '✗ À corriger' }), el('ol', {}, ...r.erreurs.map((e) => el('li', { text: e }))));
      }
      return r.ok;
    } catch (e) { toast(e.message, true); return false; }
  }

  function mesScenarios() {
    try { return JSON.parse(localStorage.getItem(CLE_STOCKAGE) || '[]'); } catch { return []; }
  }

  function dessinerMesScenarios() {
    const liste = mesScenarios();
    const ul = $('#mes-scenarios');
    if (!liste.length) { ul.replaceChildren(el('li', { class: 'vide', text: 'Aucun pour l\'instant : écrivez un script puis « Enregistrer ».' })); return; }
    ul.replaceChildren(...liste.map((s, i) => el('li', {}, el('span', { text: s.nom }),
      el('button', { type: 'button', class: 'bouton petit', text: 'Ouvrir', onclick: () => ouvrirDansEditeur(s.nom, s.texte) }),
      el('button', { type: 'button', class: 'bouton petit principal', text: 'Lancer', onclick: () => executer(s.texte, s.nom) }),
      el('button', { type: 'button', class: 'bouton petit danger', text: 'Supprimer', onclick: () => {
        const l = mesScenarios(); l.splice(i, 1); localStorage.setItem(CLE_STOCKAGE, JSON.stringify(l)); dessinerMesScenarios();
      } }))));
  }

  // ------------------------------------------------------------------ suivi

  function dessinerExecutions() {
    const zone = $('#executions');
    // Les commandes instantanées terminées (boutons) ne restent que dans le journal.
    const liste = etat.executions.filter((e) => e.etat === 'EN_COURS' || e.duree > 0 || e.etapes > 2).slice(0, 12);
    if (!liste.length) { zone.replaceChildren(el('div', { class: 'vide-suivi', text: 'Aucun scénario lancé.' })); return; }
    const maintenant = Date.now();
    zone.replaceChildren(...liste.map((e) => {
      const ecoule = (e.fin || maintenant) - e.debut;
      const part = e.etat === 'TERMINE' ? 1 : e.duree ? Math.min(1, ecoule / e.duree) : (e.faites / Math.max(1, e.etapes));
      const barre = el('span');
      barre.style.width = (part * 100).toFixed(1) + '%';
      const etatTexte = { EN_COURS: 'en cours', TERMINE: 'terminé', ARRETE: 'arrêté' }[e.etat];
      return el('div', { class: 'execution ' + e.etat },
        el('div', { class: 'tete' }, el('span', { class: 'titre', text: e.titre }), el('span', { class: 'meta', text: etatTexte })),
        el('div', { class: 'meta', text: `${e.cibles.length > 4 ? e.cibles.length + ' patients' : e.cibles.join(', ')} · ${heure(e.debut)} · ${duree(Math.min(ecoule, e.duree || ecoule))}${e.duree ? ' / ' + duree(e.duree) : ''} · ${e.qui}` }),
        el('div', { class: 'progression' }, barre),
        e.etat === 'EN_COURS' ? el('div', { class: 'boutons-groupe' },
          el('button', { type: 'button', class: 'bouton petit', text: 'Arrêter', onclick: () => arreter(e.id, false) }),
          el('button', { type: 'button', class: 'bouton petit', text: 'Arrêter et normaliser', onclick: () => arreter(e.id, true) }))
          : el('div', { class: 'boutons-groupe' },
            el('button', { type: 'button', class: 'bouton petit discret', text: 'Normaliser ces patients', onclick: () => arreter(e.id, true) })));
    }));
  }

  async function arreter(id, normaliser) {
    try {
      await poster('/api/arreter', { id, normaliser: normaliser ? '1' : '0' });
      rafraichir();
    } catch (e) { toast(e.message, true); }
  }

  function ajouterJournal(entrees) {
    if (!entrees || !entrees.length) return;
    const ol = $('#journal');
    const premiere = etat.journalN === 0;
    for (const e of entrees) {
      etat.journalN = Math.max(etat.journalN, e.n);
      const li = el('li', { class: premiere ? '' : 'nouveau' }, el('time', { text: heure(e.t) }),
        el('span', {}, el('span', { class: 'qui', text: e.qui }), e.cible ? el('span', { class: 'cible-j', text: ' → ' + e.cible }) : null, ' · ' + e.texte));
      ol.prepend(li);
    }
    while (ol.children.length > 300) ol.lastChild.remove();
  }

  // ------------------------------------------------------------------ onglets et boutons fixes

  function changerOnglet(nom) {
    document.querySelectorAll('.onglet').forEach((o) => {
      const actif = o.dataset.onglet === nom;
      o.classList.toggle('actif', actif);
      o.setAttribute('aria-selected', String(actif));
    });
    for (const n of ['patient', 'scenarios', 'editeur']) $('#onglet-' + n).hidden = n !== nom;
  }

  document.querySelectorAll('.onglet').forEach((o) => o.addEventListener('click', () => changerOnglet(o.dataset.onglet)));
  document.querySelectorAll('[data-script]').forEach((b) => b.addEventListener('click', () => executer(b.dataset.script, b.textContent.trim())));
  $('#ambiance').addEventListener('change', async (ev) => {
    const choix = ev.target;
    choix.blur();
    try {
      await poster('/api/anomalies', { probabilite: choix.value });
      toast('Alertes spontanées : ' + choix.selectedOptions[0].text.toLowerCase());
    } catch (e) { toast(e.message, true); }
    rafraichir();
  });
  $('#appliquer-anomalies').addEventListener('click', () => executer('anomalies ' + $('#anomalies').value, 'épisodes aléatoires'));
  $('#sel-tous').addEventListener('click', () => { etat.patients.forEach((p) => etat.selection.add(p.appareil)); dessinerPatients(); dessinerCible(); });
  $('#sel-aucun').addEventListener('click', () => { etat.selection.clear(); dessinerPatients(); dessinerCible(); });
  $('#tout-normal').addEventListener('click', async () => {
    try { const r = await poster('/api/normaliser', { cibles: 'tous', transition: '10s' }); toast(`${r.patients} patients reviennent à la normale`); rafraichir(); }
    catch (e) { toast(e.message, true); }
  });
  $('#tout-arreter').addEventListener('click', async () => {
    try { const r = await poster('/api/arreter', { id: 'tout' }); toast(`${r.arretes} scénario(s) arrêté(s)`); rafraichir(); }
    catch (e) { toast(e.message, true); }
  });
  $('#verifier').addEventListener('click', verifier);
  $('#lancer-script').addEventListener('click', async () => {
    if (await verifier()) executer($('#script').value, $('#nom-scenario').value || 'script');
  });
  $('#enregistrer').addEventListener('click', async () => {
    if (!(await verifier())) return;
    const nom = $('#nom-scenario').value.trim() || 'Sans titre';
    const l = mesScenarios().filter((s) => s.nom !== nom);
    l.push({ nom, texte: $('#script').value });
    localStorage.setItem(CLE_STOCKAGE, JSON.stringify(l));
    dessinerMesScenarios();
    toast(`« ${nom} » enregistré dans ce navigateur`);
  });
  $('#exporter').addEventListener('click', () => {
    const nom = ($('#nom-scenario').value.trim() || 'scenario').toLowerCase().normalize('NFD').replace(/[^a-z0-9]+/g, '-').replace(/^-|-$/g, '');
    const a = el('a', { href: URL.createObjectURL(new Blob([$('#script').value], { type: 'text/plain' })), download: nom + '.scn' });
    a.click();
    setTimeout(() => URL.revokeObjectURL(a.href), 1000);
  });
  $('#importer').addEventListener('change', async (ev) => {
    const f = ev.target.files[0];
    if (!f) return;
    if (f.size > 64 * 1024) { toast('Fichier trop gros (64 Ko au plus).', true); return; }
    ouvrirDansEditeur(f.name.replace(/\.(scn|txt)$/, ''), await f.text());
    ev.target.value = '';
  });

  dessinerMesScenarios();
  chargerScenarios();
  rafraichir();
  setInterval(rafraichir, 1000);
})();
