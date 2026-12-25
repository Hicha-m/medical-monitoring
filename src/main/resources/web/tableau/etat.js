/*
 * État de l'écran, en mémoire : chambres, alertes, séjours, soignant connecté, vue ouverte.
 * Les événements du flux le modifient, l'affichage le lit.
 */

/** chambre -> { chambre, patientId, appareilId, el, derniere, parametres: Map(type -> p) } */
export const chambres = new Map();
/** id -> alerte (actives et terminées, 24 h) */
export const alertes = new Map();
/** id d'alerte -> { par, a } : acquittements enregistrés par le serveur, identiques sur tous les écrans. */
export const acquittees = new Map();
/** Ce que toute la page partage et qui change en cours de route. */
export const etat = {
  session: {},                // soignant connecté : { identifiant, role, droits }
  seuils: {},                 // seuils du service, par paramètre
  vue: 'ensemble',            // vue affichée (menu)
  filtre: 'toutes',           // filtre des cartes : toutes, alerte, silence
  recentesChargees: false,    // les courbes de la dernière minute sont arrivées
};
/** patientId (IPP) -> séjour en cours : identité, motif, seuils propres au patient. */
export const sejours = new Map();
/** Noms déjà vus : un patient sorti garde son nom dans le journal des alertes. */
const nomsConnus = new Map();
/** « DUPONT J. (IPP) » pour les listes ; l'IPP seul si le patient est sorti ou inconnu. */
export const nomCourt = (patientId) => {
  const s = sejours.get(patientId);
  if (s) nomsConnus.set(patientId, `${s.nom.toLocaleUpperCase('fr-FR')} ${s.prenom.charAt(0)}. (${patientId})`);
  return nomsConnus.get(patientId) || `IPP ${patientId}`;
};
/** Seuil d'un paramètre pour un patient : le sien (pathologie), sinon celui par défaut. */
export const seuilDe = (patientId, type) => sejours.get(patientId)?.seuils?.[type] || etat.seuils[type];

/** Dossier ouvert : chambre (null : fermé), paramètre et période de la grande courbe, points déjà chargés. */
export const detail = { chambre: null, type: null, minutes: 10, series: new Map(), retourFocus: null };
/** Sans liste de droits (connexion désactivée), c'est le serveur qui tranche. */
export const peut = (droit) => !Array.isArray(etat.session.droits) || etat.session.droits.includes(droit);
