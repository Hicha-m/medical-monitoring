/*
 * Alertes : ce qu'on en sait (active, critique, acquittée, escaladée), leur réception et leur acquittement.
 * Une alerte arrive avant d'être écrite en base, donc d'abord sans numéro (ADR 0033).
 */
import { annoncer } from './commun.js';
import { fmtHeureCourte, valeurAffichee } from './formats.js';
import { lireJson, poster } from './reseau.js';
import { acquittees, alertes, chambres } from './etat.js';
import { majAlertesGlobales, planifierRedessin } from './rendu.js';
import { carte, majEtatCarte, parametre } from './cartes.js';

/** Ids d'alertes fermées : une photo serveur arrivée en retard ne doit pas les rouvrir. */
const fermees = new Set();
/** Alertes reçues en direct pendant un chargement de la photo serveur. */
let recuesPendantChargement = null;
/** clé d'alerte -> { niveau, a } : alertes sans réponse (1 : rappel, 2 : médecin appelé), décidé par le serveur. */
const escalades = new Map();
export const ESCALADE_MEDECIN = 2;

export const estActive = (a) => a.fin == null;
/*
 * Index des alertes actives par patient, reconstruit seulement quand les alertes changent :
 * les cartes le consultent à chaque image, un balayage de toutes les alertes coûterait trop cher
 * avec des centaines de patients.
 */
let indexActives = null;
const invaliderActives = () => { indexActives = null; };
const AUCUNE = [];

export function activesDe(patientId) {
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
export const activeDe = (patientId, type) => activesDe(patientId).find((a) => a.type === type);
export const toutesActives = () => [...alertes.values()].filter(estActive).sort((a, b) => a.debut - b.debut);

/**
 * Une alerte est affichée avant d'être écrite en base (ADR 0033) : elle arrive d'abord sans id, puis une seconde fois
 * avec, quelques millisecondes plus tard (davantage si la base est en panne). D'ici là, elle porte une clé provisoire.
 * La gravité en fait partie : une alerte aggravée garde le début de l'avertissement qu'elle remplace.
 */
export const cleProvisoire = (a) => `p:${a.patientId}|${a.type}|${a.niveau}|${a.gravite}|${a.debut}`;
const cleAlerte = (a) => (a.id == null ? cleProvisoire(a) : a.id);
/** clé provisoire -> id : alertes dont le numéro est connu. */
const numeros = new Map();
/** Clés provisoires des alertes acquittées avant d'avoir un numéro : envoyées au serveur dès qu'il arrive. */
const aAcquitter = new Set();
export const acquittementDemande = (a) => a.id == null && aAcquitter.has(cleProvisoire(a));

export const estClinique = (a) => a.niveau === 'HAUTE' || a.niveau === 'BASSE';

/** Libellé d'une alerte : « Critique · haute », « Basse », « Signal perdu »... */
export function libelleNiveau(a) {
  if (a.niveau === 'SIGNAL_PERDU') return 'Signal perdu';
  const n = a.niveau === 'HAUTE' ? 'haute' : 'basse';
  return a.gravite === 'CRITIQUE' ? `Critique · ${n}` : n.replace(/^./, (x) => x.toUpperCase());
}
export const classesAlerte = (a) => `${a.niveau}${a.gravite === 'CRITIQUE' && estClinique(a) ? ' CRITIQUE' : ''}`;
/** Niveau d'escalade d'une alerte en cours : 0 si elle est acquittée ou terminée. */
export const niveauEscalade = (a) => (estActive(a) && !acquittees.has(a.id) ? escalades.get(cleAlerte(a))?.niveau || 0 : 0);
export const estCritique = (a) => estClinique(a) && a.gravite === 'CRITIQUE';
/** Marque de gravité doublant la couleur (daltonisme) : trois, deux ou un point d'exclamation. */
export const marqueGravite = (a) => (estCritique(a) ? '!!!' : estClinique(a) ? '!!' : '!');

/** Ordre du bandeau : médecin appelé, critiques, rappels, avertissements, signaux perdus, puis les acquittées. */
export function rang(a) {
  if (acquittees.has(a.id)) return 5;
  const e = niveauEscalade(a);
  return e === ESCALADE_MEDECIN ? 0 : estCritique(a) ? 1 : e ? 2 : estClinique(a) ? 3 : 4;
}
export const texteAcquittement = (id) => {
  const q = acquittees.get(id);
  return q ? `acquittée par ${q.par} à ${fmtHeureCourte.format(q.a)}` : '';
};

export function recevoirAlerte(a, enDirect) {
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

/** Le serveur signale une alerte restée sans réponse. */
export function recevoirEscalade(e) {
  const cle = cleAlerte(e.alerte);
  if (fermees.has(cle)) return;
  escalades.set(cle, { niveau: e.niveau, a: e.a });
  annoncer('annonce-alerte', `${e.niveau === ESCALADE_MEDECIN ? 'Médecin appelé' : 'Alerte sans réponse'}, chambre ${e.alerte.chambre}`);
  const c = chambres.get(e.alerte.chambre);
  if (c) majEtatCarte(c);
  majAlertesGlobales();
}

export async function chargerEscalades() {
  const liste = await lireJson('/api/escalades');
  if (!liste) return;
  escalades.clear();
  for (const e of liste) escalades.set(cleAlerte(e.alerte), { niveau: e.niveau, a: e.a });
  for (const c of chambres.values()) majEtatCarte(c);
  majAlertesGlobales();
}

/**
 * Acquittement enregistré par le serveur (qui, quand), noté au journal d'audit et diffusé à tous les écrans :
 * l'infirmière du poste voisin voit tout de suite que l'alerte est prise en compte.
 * Une alerte qui n'a pas encore son numéro est retenue, et acquittée dès qu'il arrive (recevoirAlerte). D'ici là elle
 * continue de sonner : les autres écrans ne savent pas encore que quelqu'un s'en occupe.
 */
export async function acquitter(liste, chambre) {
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

export function recevoirAcquittement(q) {
  acquittees.set(q.alerteId, { par: q.par, a: q.a });
  const a = alertes.get(q.alerteId);
  if (a) { const c = chambres.get(a.chambre); if (c) majEtatCarte(c); }
  majAlertesGlobales();
}

export async function chargerAcquittements() {
  const liste = await lireJson('/api/acquittements');
  if (!liste) return;
  acquittees.clear();
  for (const q of liste) recevoirAcquittement(q);
}

/** Photo serveur des alertes (24 h) : resynchronise après chargement ou reconnexion. */
export async function chargerAlertes() {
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
