/*
 * Alertes à faire sonner, transmises à l'alarme sonore (alarme.js, ADR 0023).
 */
import { $, annoncer } from './commun.js';
import { acquittees, alertes } from './etat.js';
import { cleProvisoire, estActive, estClinique, estCritique, niveauEscalade } from './alertes.js';

const alarme = window.MedmonAlarme.creer({ bouton: $('son'), annoncer: (t) => annoncer('annonce-info', t) });
let sonPrevu = false;

/** Plusieurs alertes changées d'un coup : un seul calcul du son. */
export function prevoirSon() {
  if (sonPrevu) return;
  sonPrevu = true;
  queueMicrotask(() => { sonPrevu = false; majSon(); });
}

export function majSon(initial = false) {
  alarme.mettreAJour([...alertes].filter(([, a]) => estActive(a) && !acquittees.has(a.id)).map(([, a]) => ({
    cle: cleProvisoire(a),   // la même avec et sans id : l'alerte ne sonne pas deux fois
    motif: estCritique(a) ? 'critique' : estClinique(a) ? 'avertissement' : 'technique', escalade: niveauEscalade(a),
  })), initial);
}
