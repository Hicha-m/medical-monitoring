/*
 * Seuils d'alerte : affichage et réglage, pour un patient (ADR 0025) ou pour tout le service (ADR 0027).
 */
import { $, annoncer, couleurType, ecrire, infoType } from './commun.js';
import { abreviation, fmtDateHeure, instantMs, limite, patients, valeurAffichee } from './formats.js';
import { lireJson, poster } from './reseau.js';
import { chambres, detail, etat, peut, sejours } from './etat.js';
import { plusieursServices } from './services.js';
import { majPlage } from './cartes.js';
import { chargerSejours } from './sejours.js';

/** Réglage ouvert : { cible, type, el (formulaire), origine } ; un seul à la fois. */
export let reglage = null;
/** Seuils du service : { seuils, origine (configuration), reglages }. */
let service = null;
const CHAMPS_SEUIL = ['critiqueMin', 'min', 'max', 'critiqueMax'];

/**
 * Les deux listes de seuils se règlent avec le même formulaire. {@code etat()} donne les seuils affichés, ceux
 * auxquels on peut revenir et les réglages déjà faits ; null si rien n'est réglable.
 */
export const CIBLE_PATIENT = {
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

export function majSeuils() {
  const c = chambres.get(detail.chambre);
  if (!c || reglage?.cible === CIBLE_PATIENT) return;   // un réglage en cours de saisie n'est pas effacé par une mise à jour
  const s = sejours.get(c.patientId);
  const reglable = Boolean(s) && peut('REGLER_SEUILS');
  $('seuils-note').textContent = !s ? 'Patient non identifié : seuils du service, réglables après son admission.'
      : reglable ? 'Propres à ce patient. Un changement vaut tout de suite, sur tous les écrans.'
      : 'Propres à ce patient. Seul un médecin peut les changer.';
  remplirListe(CIBLE_PATIENT, s?.seuils || etat.seuils, s?.reglages, reglable);
}

export function majSeuilsService() {
  if (reglage?.cible === CIBLE_SERVICE) return;
  const reglable = Boolean(service) && peut('REGLER_SEUILS');
  $('seuils-service-note').textContent = !service ? 'Seuils indisponibles : le poste ne répond pas.'
      : (plusieursServices() ? 'Les mêmes pour tous les services. ' : '')
        + (reglable ? 'Un changement vaut tout de suite, sur tous les écrans.' : 'Seul un médecin peut les changer.');
  remplirListe(CIBLE_SERVICE, service?.seuils || {}, service?.reglages, reglable);
  majExceptions();
}

/** Combien de patients ont d'autres seuils que ceux du service, paramètre par paramètre. */
export function majExceptions() {
  if (etat.vue !== 'seuils-service' || !service) return;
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

/** Le dossier change ou se ferme : une saisie en cours pour ce patient est abandonnée. */
export function oublierReglagePatient() {
  if (reglage?.cible === CIBLE_PATIENT) reglage = null;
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
export function majEssai() {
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

export async function chargerService() {
  recevoirService(await lireJson('/api/seuils/service'));
}

/** Seuils du service lus ou changés par un médecin : les patients non identifiés les suivent aussi. */
export function recevoirService(s) {
  if (s) { service = s; etat.seuils = s.seuils; }
  for (const c of chambres.values()) for (const p of c.parametres.values()) majPlage(p);
  majSeuilsService();
}
