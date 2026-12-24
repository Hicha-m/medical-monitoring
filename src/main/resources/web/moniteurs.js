/**
 * Lits et moniteurs :
 *   - bandeau « lit déjà occupé » : admission refusée, avec le bouton qui confirme le départ de l'occupant (ADR 0030) ;
 *   - vue « Moniteurs » : état de chaque appareil (ADR 0031), relue toutes les 2 s tant qu'elle est affichée.
 * app.js lui prête ses fonctions réseau (brancher) et lui passe les événements « lits ».
 */
(() => {
  'use strict';
  const $ = (id) => document.getElementById(id);
  const PERIODE_MS = 2000;
  /** Ordre d'affichage : ce qui demande une action d'abord. */
  const ETATS = [['DECONNECTE', 'Déconnectés'], ['EN_PANNE', 'En panne'], ['ASSOCIE', 'Associés'], ['CONNECTE', 'Connectés'], ['DISPONIBLE', 'Disponibles']];
  const rang = Object.fromEntries(ETATS.map(([e], i) => [e, i]));
  const REFUS_VISIBLES = 2;
  const fmtHeure = new Intl.DateTimeFormat('fr-FR', { hour: '2-digit', minute: '2-digit', second: '2-digit' });
  const fmtDate = new Intl.DateTimeFormat('fr-FR', { day: '2-digit', month: '2-digit', hour: '2-digit', minute: '2-digit' });

  let outils = null;
  let liste = [];
  let filtre = null;
  let minuterie = null;
  let refus = [];
  const lignes = new Map();

  const element = (nom, classe, texte) => {
    const e = document.createElement(nom);
    if (classe) e.className = classe;
    if (texte != null) e.textContent = texte;
    return e;
  };
  const ecrire = (e, texte) => { if (e.textContent !== texte) e.textContent = texte; };

  // ------------------------------------------------------------------ lit déjà occupé
  function lieu(r) { return `${outils.lieuLong(r)}${r.lit ? ', lit ' + r.lit : ''}`; }

  function recevoirRefus(nouveaux) {
    const connus = new Set(refus.map((r) => r.sejour + r.chambre));
    for (const r of nouveaux) {
      if (!connus.has(r.sejour + r.chambre)) outils.annoncer('annonce-info', `${lieu(r)} déjà occupé : ${r.patient} attend.`);
    }
    refus = nouveaux;
    const zone = $('lits-refus');
    zone.hidden = refus.length === 0;
    zone.replaceChildren(...refus.slice(0, REFUS_VISIBLES).map((r) => {
      const p = element('div', 'lit-refus');
      const texte = element('p');
      texte.append(element('strong', null, `${lieu(r)} : déjà occupé. `),
        `${r.transfert ? 'Transfert' : 'Admission'} de ${r.patient} en attente, ${r.occupant.patient} n’est pas sorti.`);
      const b = element('button', 'bouton', 'Libérer le lit');
      b.type = 'button';
      b.setAttribute('aria-label', `Libérer le lit : ${r.occupant.patient} est parti`);
      b.addEventListener('click', () => confirmer(r));
      p.append(texte, b);
      return p;
    }));
    if (refus.length > REFUS_VISIBLES) {
      const reste = refus.length - REFUS_VISIBLES;
      zone.append(element('p', 'lit-reste', `et ${reste} ${reste > 1 ? 'autres lits' : 'autre lit'} à vérifier`));
    }
  }

  async function chargerRefus() {
    const l = await outils.lireJson('/api/lits/refus');
    if (l) recevoirRefus(l);
  }

  function confirmer(r) {
    const d = $('liberer');
    $('liberer-titre').textContent = `${r.occupant.patient} a quitté la chambre ${r.chambre} ?`;
    $('liberer-texte').textContent = `Son séjour sera clos et ses alertes fermées. ${r.patient} prendra le lit. `
      + 'Vérifiez dans la chambre avant de confirmer : un séjour clos ne se rouvre pas.';
    $('liberer-oui').textContent = 'Oui, libérer le lit';
    d.returnValue = 'non';
    d.showModal();
    d.addEventListener('close', async () => {
      if (d.returnValue !== 'oui') return;
      const rep = await outils.poster('/api/lits/liberer', { sejour: r.occupant.sejour }).catch(() => null);
      if (rep && rep.ok) outils.annoncer('annonce-info', `${lieu(r)} libéré.`);
      await chargerRefus();
      // Toujours en attente : dire pourquoi, au lieu de laisser croire que c'est fait.
      if ((!rep || !rep.ok) && refus.some((x) => x.sejour === r.sejour)) {
        const erreur = rep ? (await rep.json().catch(() => ({}))).erreur : 'le poste ne répond pas';
        $('lits-refus').append(element('p', 'lit-reste', `Lit non libéré : ${erreur || 'erreur ' + rep.status}`));
      }
    }, { once: true });
  }

  // ------------------------------------------------------------------ moniteurs
  function montrer(visible) {
    clearInterval(minuterie);
    minuterie = null;
    if (!visible) return;
    charger();
    minuterie = setInterval(() => { if (!document.hidden) charger(); }, PERIODE_MS);
  }

  async function charger() {
    const l = await outils.lireJson('/api/moniteurs');
    if (!l) { ecrire($('moniteurs-resume'), 'Liste non actualisée : le poste ne répond pas'); return; }
    liste = l;
    for (const m of l) outils.noterService(m.chambre, m.unite);
    if (minuterie) afficher();
  }

  function afficher() {
    const comptes = {};
    const affiches = liste.filter((m) => outils.dansService(m.unite));
    for (const m of affiches) comptes[m.etat] = (comptes[m.etat] || 0) + 1;
    majFiltres(comptes, affiches.length);
    const aVoir = (comptes.DECONNECTE || 0) + (comptes.EN_PANNE || 0);
    ecrire($('moniteurs-resume'), aVoir ? `${aVoir} à vérifier sur ${affiches.length}` : `${affiches.length} moniteurs, rien à signaler`);
    const visibles = affiches.filter((m) => !filtre || m.etat === filtre).sort((a, b) => rang[a.etat] - rang[b.etat]);
    const presents = new Set(visibles.map((m) => m.appareil));
    for (const [id, tr] of lignes) if (!presents.has(id)) { tr.remove(); lignes.delete(id); }
    const corps = $('moniteurs-corps');
    visibles.forEach((m, i) => {
      const tr = ligne(m);
      if (corps.children[i] !== tr) corps.insertBefore(tr, corps.children[i] || null);
    });
    $('moniteurs-vide').hidden = visibles.length > 0;
    ecrire($('moniteurs-vide'), liste.length ? 'Aucun moniteur dans cet état.' : 'Aucun moniteur connu pour l’instant.');
  }

  function majFiltres(comptes, total) {
    const zone = $('filtres-moniteurs');
    if (!zone.children.length) {
      for (const [etat, nom] of [[null, 'Tous'], ...ETATS]) {
        const b = element('button', null, nom + ' ');
        b.type = 'button';
        b.append(element('span', 'compte'));
        b.etat = etat;
        b.addEventListener('click', () => { filtre = etat; afficher(); });
        zone.append(b);
      }
    }
    for (const b of zone.children) {
      b.setAttribute('aria-pressed', String(b.etat === filtre));
      ecrire(b.querySelector('.compte'), String(b.etat ? comptes[b.etat] || 0 : total));
    }
  }

  /** Ligne d'un moniteur, gardée d'une lecture à l'autre : seul le texte changé est réécrit. */
  function ligne(m) {
    let tr = lignes.get(m.appareil);
    if (!tr) {
      tr = element('tr');
      tr.append(element('th'), element('td'), element('td'), element('td'), element('td'), element('td', 'heure'), element('td', 'heure'));
      tr.cells[0].scope = 'row';
      tr.cells[1].append(element('span'));
      lignes.set(m.appareil, tr);
    }
    const [appareil, etat, chambre, patient, detail, mesure, perdues] = tr.cells;
    ecrire(appareil, m.appareil);
    const pastille = etat.firstChild;
    if (pastille.dataset.etat !== m.etat) { pastille.className = 'etat-moniteur ' + m.etat; pastille.dataset.etat = m.etat; }
    ecrire(pastille, m.etatLibelle);
    ecrire(chambre, m.chambre ? m.chambre + (m.lit ? ' ' + m.lit : '') + outils.suffixeService(m.unite) : '—');
    ecrire(patient, m.patient || (m.patientId ? `Non identifié (IPP ${m.patientId})` : '—'));
    const depuis = !m.relie && m.relieDepuis && m.etat === 'DECONNECTE' ? ` depuis ${heure(m.relieDepuis)}` : '';
    ecrire(detail, m.detail ? m.detail + depuis : m.etat === 'DISPONIBLE' ? (m.relie ? 'Allumé, sans patient' : 'En veille, sans patient') : '—');
    ecrire(mesure, m.derniereMesure ? heure(m.derniereMesure) : '—');
    ecrire(perdues, m.perdues == null ? '—' : m.perdues.toLocaleString('fr-FR'));
    return tr;
  }

  const heure = (ms) => (Date.now() - ms > 12 * 3600 * 1000 ? fmtDate : fmtHeure).format(ms);

  window.MedmonMoniteurs = { brancher(o) { outils = o; }, montrer, charger, afficher() { if (minuterie) afficher(); }, chargerRefus, recevoirRefus };
})();
