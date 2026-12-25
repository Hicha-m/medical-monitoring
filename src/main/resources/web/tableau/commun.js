/*
 * Base de l'écran : réglages, couleurs, présentation de chaque paramètre vital, petits outils du DOM. N'importe rien.
 */

export const FENETRE_CARTE_MS = 60 * 1000;        // courbe des cartes : dernière minute
export const SILENCE_MS = 5000;                   // appareil silencieux au-delà
export const IMAGE_MIN_MS = 1000 / 30;            // rendu continu plafonné à 30 images/s
export const RETARD_MIN_MS = 100, RETARD_MAX_MS = 2000;  // retard de la courbe = intervalle estimé, borné

const css = getComputedStyle(document.documentElement);
export const couleur = (nom) => css.getPropertyValue(nom).trim();
export const C = {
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
export const PARAMETRES = {
  FREQUENCE_CARDIAQUE: { abr: 'FC', nom: 'Fréq. cardiaque', couleur: C.vital, dec: 0, ordre: 1, courbe: true },
  SATURATION_OXYGENE: { abr: 'SpO₂', nom: 'Saturation', couleur: '#3cc8f0', dec: 0, ordre: 2, courbe: true },
  PRESSION_SYSTOLIQUE: { abr: 'PA', nom: 'PA systolique', couleur: '#ff6b70', dec: 0, ordre: 3 },
  PRESSION_DIASTOLIQUE: { abr: 'PAD', nom: 'PA diastolique', couleur: '#ff6b70', dec: 0, ordre: 4, dansSystolique: true },
  FREQUENCE_RESPIRATOIRE: { abr: 'FR', nom: 'Respiration', couleur: '#f5d547', dec: 0, ordre: 5 },
  TEMPERATURE: { abr: 'T°', couleur: '#d7a6ff', dec: 1, ordre: 6 },
};
export const infoType = (type) => PARAMETRES[type] || { abr: null, couleur: '#6aa9ff', dec: 1, ordre: 99 };
export const couleurType = (type) => infoType(type).couleur;

export const $ = (id) => document.getElementById(id);

export function annoncer(id, texte) {
  const zone = $(id);
  zone.textContent = '';
  setTimeout(() => { zone.textContent = texte; }, 50);
}

/** N'écrit que si le texte change : un lecteur d'écran ne relit pas la même phrase à chaque mesure. */
export function ecrire(el, texte) { if (el.textContent !== texte) el.textContent = texte; }
