/*
 * Débit de mesures reçues : par minute, et courbe des cinq dernières minutes.
 */
import { statsRendu } from './rendu.js';

const SEAU_DEBIT_MS = 10000;               // débit de mesures : seaux de 10 s
const NB_SEAUX_DEBIT = 30;                 // sur 5 minutes
export const debit = { seaux: new Array(NB_SEAUX_DEBIT).fill(0), seauCourant: Math.floor(Date.now() / SEAU_DEBIT_MS) };

/** Mesures reçues par seconde sur la dernière minute (débit affiché), en anneau de 60 cases. */
export const parSeconde = { cases: new Array(60).fill(0), seconde: Math.floor(Date.now() / 1000) };

export function tournerSecondes() {
  const s = Math.floor(Date.now() / 1000);
  for (let i = 0, n = Math.min(60, s - parSeconde.seconde); i < n; i++) parSeconde.cases[(parSeconde.seconde + 1 + i) % 60] = 0;
  parSeconde.seconde = s;
}

export function compterMesure() {
  statsRendu.mesures++;
  tournerSecondes();
  parSeconde.cases[parSeconde.seconde % 60]++;
  tournerSeaux();
  debit.seaux[debit.seaux.length - 1]++;
}

export function tournerSeaux() {
  const courant = Math.floor(Date.now() / SEAU_DEBIT_MS);
  const ecart = Math.min(NB_SEAUX_DEBIT, courant - debit.seauCourant);
  for (let i = 0; i < ecart; i++) { debit.seaux.shift(); debit.seaux.push(0); }
  debit.seauCourant = courant;
}
