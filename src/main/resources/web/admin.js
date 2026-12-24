// Page d'administration : comptes, appareils et certificats, journal d'audit. Aucune donnée de patient ici.
(() => {
  'use strict';
  const $ = (id) => document.getElementById(id);
  const ROLES = { INFIRMIER: 'Infirmier', MEDECIN: 'Médecin', ADMIN: 'Administrateur' };
  const STATUTS = { OK: 'Tout fonctionne', DEGRADE: 'À surveiller', PANNE: 'En panne' };
  const PROBLEMES = {
    DEMARRAGE: 'Le poste démarre.',
    BASE_INJOIGNABLE: 'La base de données ne répond pas : l’affichage continue, mais plus rien n’est enregistré.',
    ALERTES_NON_ENREGISTREES: 'Des alertes attendent d’être enregistrées en base.',
    ECRITURE_EN_RETARD: 'L’enregistrement des mesures prend du retard.',
    AUCUN_APPAREIL: 'Aucun appareil n’est connecté.',
    CERTIFICAT_EXPIRE_BIENTOT: 'Le certificat du poste expire dans moins de 30 jours.',
    SAUVEGARDE_ABSENTE: 'Aucune sauvegarde n’a encore été faite.',
    SAUVEGARDE_ANCIENNE: 'La dernière sauvegarde est trop ancienne.',
    SAUVEGARDE_EN_ECHEC: 'La dernière tentative de sauvegarde a échoué.',
    DIAGNOSTIC_IMPOSSIBLE: 'Le poste n’arrive pas à vérifier son propre état.',
  };
  const ACTIONS = {
    CONNEXION: 'Connexion', CONNEXION_REFUSEE: 'Connexion refusée', DECONNEXION: 'Déconnexion', ACQUITTEMENT: 'Acquittement',
    ACCES_REFUSE: 'Accès refusé', COMPTE_CREE: 'Compte créé', COMPTE_MODIFIE: 'Compte modifié', COMPTE_SUPPRIME: 'Compte supprimé',
    ESCALADE: 'Escalade', REGLAGE_SEUIL: 'Réglage d\'un seuil', EXPORT_FHIR: 'Export FHIR', EXPORT_PDF: 'Export du bilan (PDF)', EXPORT_HL7: 'Export HL7',
    APPAREIL_REVOQUE: 'Appareil révoqué', APPAREIL_RETABLI: 'Appareil rétabli', ADMISSION: 'Admission', SORTIE: 'Sortie',
    ADMISSION_REFUSEE: 'Admission refusée, lit occupé', LIT_LIBERE: 'Lit libéré à la main', TRANSFERT: 'Transfert',
  };
  let moi = null;

  const date = (ms) => new Date(ms).toLocaleString('fr-FR', { dateStyle: 'short', timeStyle: 'medium' });
  const jour = (ms) => new Date(ms).toLocaleDateString('fr-FR');
  const serie = (s) => (s === '*' ? 'Tous' : s.length > 16 ? s.slice(0, 16) + '…' : s);

  function cellule(contenu, classe) {
    const td = document.createElement('td');
    if (contenu instanceof Node) td.append(contenu); else td.textContent = contenu ?? '';
    if (classe) td.className = classe;
    return td;
  }
  function ligne(...cellules) {
    const tr = document.createElement('tr');
    tr.append(...cellules.map((c) => (c instanceof HTMLTableCellElement ? c : cellule(c))));
    return tr;
  }
  function bouton(texte, classe, action, description) {
    const b = document.createElement('button');
    b.type = 'button'; b.className = 'bouton ' + classe; b.textContent = texte;
    if (description) b.setAttribute('aria-label', description);
    b.addEventListener('click', action);
    return b;
  }
  function annoncer(texte, erreur = false) {
    const m = $('message');
    m.textContent = texte; m.classList.toggle('erreur', erreur); m.hidden = false;
  }

  async function lire(url) {
    const r = await fetch(url, { cache: 'no-store' });
    if (r.status === 401) { location.href = '/connexion.html'; throw new Error('session terminée'); }
    if (!r.ok && url !== '/api/sante') throw new Error('réponse ' + r.status);
    return r.json();
  }
  async function agir(url, champs) {
    const r = await fetch(url, { method: 'POST', headers: { 'X-Medmon-Action': '1' }, body: new URLSearchParams(champs) });
    if (r.status === 401) { location.href = '/connexion.html'; throw new Error('session terminée'); }
    const json = await r.json();
    if (!r.ok) throw new Error(json.erreur || 'réponse ' + r.status);
    return json;
  }
  /** Exécute une action, annonce le résultat et relit la page. */
  async function executer(action, succes) {
    try {
      const r = await action();
      annoncer(typeof succes === 'function' ? succes(r) : succes);
      return r;
    } catch (e) {
      annoncer('Échec : ' + e.message, true);
      return null;
    } finally {
      actualiser();
    }
  }

  function confirmer(titre, texte, oui, avecMotif = false) {
    const d = $('confirmation');
    $('confirmation-titre').textContent = titre;
    $('confirmation-texte').textContent = texte;
    $('confirmation-oui').textContent = oui;
    $('confirmation-motif').hidden = !avecMotif;
    const champ = d.querySelector('input');
    champ.value = '';
    d.returnValue = 'non';
    d.showModal();
    return new Promise((ok) => d.addEventListener('close', () => ok(d.returnValue === 'oui' ? { motif: champ.value } : null), { once: true }));
  }
  function montrerMotDePasse(r) {
    if (!r || !r.motDePasse) return;
    $('mdp-titre').textContent = 'Mot de passe de ' + r.identifiant;
    $('mdp-valeur').textContent = r.motDePasse;
    $('mot-de-passe').showModal();
  }
  $('mot-de-passe').addEventListener('close', () => { $('mdp-valeur').textContent = ''; });

  function afficherComptes(comptes) {
    $('comptes').replaceChildren(...comptes.map((c) => {
      const choix = document.createElement('select');
      choix.setAttribute('aria-label', 'Rôle de ' + c.identifiant);
      for (const [v, l] of Object.entries(ROLES)) choix.add(new Option(l, v, false, v === c.role));
      choix.disabled = c.identifiant === moi;
      choix.addEventListener('change', () => { choix.blur(); executer(
        () => agir('/api/admin/comptes/enregistrer', { identifiant: c.identifiant, role: choix.value }),
        c.identifiant + ' est maintenant ' + ROLES[choix.value].toLowerCase() + '.'); });
      const actions = document.createDocumentFragment();
      actions.append(bouton('Nouveau mot de passe', 'secondaire', async () => {
        if (!await confirmer('Changer le mot de passe de ' + c.identifiant + ' ?', 'Ses sessions ouvertes seront fermées.', 'Changer')) return;
        montrerMotDePasse(await executer(() => agir('/api/admin/comptes/enregistrer',
          { identifiant: c.identifiant, role: c.role, nouveauMotDePasse: '1' }), 'Mot de passe changé.'));
      }, 'Nouveau mot de passe pour ' + c.identifiant));
      if (c.identifiant !== moi) {
        actions.append(bouton('Supprimer', 'secondaire', async () => {
          if (!await confirmer('Supprimer ' + c.identifiant + ' ?', 'Ses sessions ouvertes seront fermées tout de suite.', 'Supprimer')) return;
          executer(() => agir('/api/admin/comptes/supprimer', { identifiant: c.identifiant }), 'Compte supprimé.');
        }, 'Supprimer ' + c.identifiant));
      }
      return ligne(c.identifiant, cellule(choix), cellule(actions));
    }));
  }

  async function revoquer(appareil, numero) {
    const r = await confirmer('Révoquer ' + appareil + ' ?',
      (numero ? 'Ce certificat sera refusé' : 'Tous les certificats de cet appareil seront refusés')
      + ' et sa connexion coupée tout de suite. Le patient n’est plus surveillé par cet appareil.', 'Révoquer', true);
    if (!r) return;
    executer(() => agir('/api/admin/appareils/revoquer', { appareil, serie: numero || '', motif: r.motif }),
      (x) => (x.enregistree ? appareil + ' est révoqué.'
        : appareil + ' est révoqué, mais la base ne répond pas : la révocation sera perdue au redémarrage, refaites-la ensuite.'));
  }

  function afficherAppareils({ connectes, revoques }) {
    $('appareils-note').textContent = connectes.length + (connectes.length > 1 ? ' appareils' : ' appareil');
    $('connectes').replaceChildren(...connectes.map((a) => ligne(a.appareil, cellule(serie(a.serie), 'admin-serie'), jour(a.expiration),
      a.adresse, a.perdues === null ? '—' : a.perdues.toLocaleString('fr-FR'), cellule(bouton('Révoquer', 'secondaire', () => revoquer(a.appareil, a.serie), 'Révoquer ' + a.appareil)))));
    $('revoques-vide').hidden = revoques.length > 0;
    $('revoques').replaceChildren(...revoques.map((r) => ligne(r.appareil, cellule(serie(r.serie), 'admin-serie'), r.motif, r.par, date(r.le),
      cellule(bouton('Rétablir', 'secondaire', () => executer(
        () => agir('/api/admin/appareils/retablir', { appareil: r.appareil, serie: r.serie }), r.appareil + ' peut se reconnecter.'),
      'Rétablir ' + r.appareil)))));
  }

  function afficherEtat(s) {
    $('etat').textContent = STATUTS[s.statut] || s.statut;
    $('etat').className = 'etiquette ' + s.statut;
    $('etat-note').textContent = s.derniereSauvegardeHeures === undefined ? ''
      : 'Dernière sauvegarde : ' + (s.derniereSauvegardeHeures < 1 ? 'moins d’une heure' : 'il y a ' + s.derniereSauvegardeHeures + ' h');
    $('problemes').replaceChildren(...s.problemes.map((p) => {
      const li = document.createElement('li'); li.textContent = PROBLEMES[p] || p; return li;
    }));
  }

  function afficherAudit(entrees) {
    $('audit').replaceChildren(...entrees.map((e) => ligne(cellule(date(e.horodatage), 'heure'), e.utilisateur,
      ACTIONS[e.action] || e.action, e.detail, e.adresse)));
  }

  /** Une liste déroulante ouverte ne doit pas être remplacée sous le curseur. */
  const enSaisie = () => document.activeElement && document.activeElement.closest('#comptes select');

  async function actualiser() {
    await Promise.allSettled([
      lire('/api/sante').then(afficherEtat),
      lire('/api/admin/comptes').then((c) => { if (!enSaisie()) afficherComptes(c); }),
      lire('/api/admin/appareils').then(afficherAppareils),
      lire('/api/audit').then(afficherAudit),
    ]);
  }

  $('nouveau-compte').addEventListener('submit', async (e) => {
    e.preventDefault();
    const f = e.target;
    const champs = Object.fromEntries(new FormData(f));
    if ([...$('comptes').rows].some((r) => r.cells[0].textContent === champs.identifiant)) {
      annoncer('Le compte ' + champs.identifiant + ' existe déjà.', true);
      return;
    }
    const r = await executer(() => agir('/api/admin/comptes/enregistrer', champs), 'Compte créé.');
    if (r) { f.reset(); montrerMotDePasse(r); }
  });
  $('revoquer-hors-ligne').addEventListener('submit', async (e) => {
    e.preventDefault();
    await revoquer(e.target.appareil.value.trim(), null);
    e.target.reset();
  });

  lire('/api/session').then((s) => {
    moi = s.identifiant;
    $('session-nom').textContent = s.identifiant;
    actualiser();
    setInterval(() => { if (!document.hidden) actualiser(); }, 5000);
  });
})();
