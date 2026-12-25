/*
 * Cartes de la vue « Patients » : identité, valeurs, courbes de la dernière minute, état et filtre.
 */
import { $, C, couleurType, FENETRE_CARTE_MS, infoType, PARAMETRES, RETARD_MAX_MS, RETARD_MIN_MS, SILENCE_MS } from './commun.js';
import { abreviation, comparerChambres, fmtJour, limite, valeurAffichee } from './formats.js';
import { acquittees, chambres, etat, sejours, seuilDe } from './etat.js';
import { chambreAffichee, nomService, plusieursServices, serviceCourt, serviceDeChambre } from './services.js';
import { activeDe, activesDe, estClinique, estCritique, niveauEscalade } from './alertes.js';
import { tracerSerie } from './courbes.js';
import { cartesSales, observateur } from './rendu.js';
import { chargerHistoriqueCarte } from './mesures.js';
import { ouvrirDetail } from './detail.js';

/**
 * Identité affichée sur la carte : « DUPONT Jeanne », « 72 ans · Exacerbation de BPCO ». Comme sur un bracelet,
 * le nom ne va jamais sans la date de naissance et l'IPP (infobulle) : deux patients peuvent porter le même nom.
 * Sans séjour connu (admission pas encore reçue), le patient est « non identifié » mais surveillé.
 */
export function majIdentite(c) {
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

export function carte(chambre, patientId, appareilId) {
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
export function texteValeur(c, p) {
  const v = valeurAffichee(p.points.at(-1).v, p.type);
  if (p.type !== 'PRESSION_SYSTOLIQUE') return v;
  const d = c.parametres.get('PRESSION_DIASTOLIQUE');
  return d?.points.length ? `${v}/${valeurAffichee(d.points.at(-1).v, d.type)}` : v;
}

export function parametre(c, type, libelle, unite) {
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
  if (etat.recentesChargees) chargerHistoriqueCarte(c, p);
  return p;
}

export function majPlage(p) {
  const patient = p.carte?.patientId;
  const types = p.type === 'PRESSION_SYSTOLIQUE' ? [p.type, 'PRESSION_DIASTOLIQUE'] : [p.type];
  p.plageEl.textContent = types.map((t) => textePlage(patient, t)).filter(Boolean).join(' / ');
  const regle = types.map((t) => sejours.get(patient)?.reglages?.[t]).find(Boolean);
  p.plageEl.classList.toggle('reglee', Boolean(regle));
  p.plageEl.title = regle ? `Seuils d'alerte réglés par ${regle.par}` : 'Seuils d\'alerte';
  if (p.type === 'PRESSION_DIASTOLIQUE') { const sys = p.carte?.parametres.get('PRESSION_SYSTOLIQUE'); if (sys) majPlage(sys); }
}

export function textePlage(patientId, type) {
  const s = seuilDe(patientId, type);
  return s ? `${limite(s.min, type)}–${limite(s.max, type)}` : '';
}

/** Retard d'affichage de la courbe : un intervalle de mesure, pour avoir toujours le point suivant. */
export const retardCourbe = (p) => Math.min(RETARD_MAX_MS, Math.max(RETARD_MIN_MS, p.intervalle * 1.1));

export function dessinerParametreCarte(c, p, maintenant = Date.now()) {
  if (!infoType(p.type).courbe && PARAMETRES[p.type]) return;   // case chiffrée, pas de courbe
  const muet = activeDe(c.patientId, p.type)?.niveau === 'SIGNAL_PERDU';
  const enAlerte = c.el.classList.contains('HAUTE') || c.el.classList.contains('BASSE');
  const coul = muet || (c.el.classList.contains('silencieuse') && !enAlerte) ? C.silence : couleurType(p.type);
  // La fenêtre glisse en continu ; la courbe a un intervalle de retard sur le chiffre affiché.
  const fin = maintenant - retardCourbe(p);
  tracerSerie(p.canvas, { type: p.type, points: p.points, debut: fin - FENETRE_CARTE_MS, fin, couleurLigne: coul, tRendu: fin,
                          seuil: seuilDe(c.patientId, p.type) });
}

export function majEtatCarte(c) {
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

export function marquerAlerte(el, a) {
  for (const n of ['HAUTE', 'BASSE', 'SIGNAL_PERDU']) el.classList.toggle(n, a?.niveau === n);
  el.classList.toggle('CRITIQUE', Boolean(a) && estCritique(a));
}

export function appliquerFiltre(c) {
  const enAlerte = c.el.classList.contains('HAUTE') || c.el.classList.contains('BASSE') || c.el.classList.contains('SIGNAL_PERDU');
  const silencieuse = c.el.classList.contains('silencieuse');
  c.el.hidden = !chambreAffichee(c.chambre) || (etat.filtre === 'alerte' && !enAlerte) || (etat.filtre === 'silence' && !silencieuse);
}

export function retirerCarte(c) {
  observateur?.unobserve(c.el);
  c.el.remove();
  chambres.delete(c.chambre);
  cartesSales.delete(c);
}

export function changerFiltre(f) {
  etat.filtre = f;
  for (const b of document.querySelectorAll('#filtres button')) b.setAttribute('aria-pressed', String(b.dataset.filtre === f));
  for (const c of chambres.values()) appliquerFiltre(c);
  const visibles = [...chambres.values()].filter((c) => !c.el.hidden).length;
  $('filtre-vide').hidden = visibles > 0 || chambres.size === 0;
}
