/*
 * Soignant connecté, et fin de sa session (ADR 0039). Après 12 h, l'écran continue d'afficher et de sonner ; pour agir,
 * il faut redonner un mot de passe, sur place : quitter la page couperait l'alarme.
 */
import { $, annoncer } from './commun.js';
import { lireJson } from './reseau.js';
import { etat, peut } from './etat.js';
import { majAlertesGlobales } from './rendu.js';
import { majSeuils, majSeuilsService } from './seuils.js';
import { connecter } from './flux.js';

const VERIFICATION_MS = 60000;
const ERREURS = {
  identifiants: 'Identifiant ou mot de passe incorrect.',
  bloque: 'Trop de tentatives. Réessayez dans une minute.',
};

export async function chargerSession() {
  const s = await lireJson('/api/session');
  if (!s) return;
  etat.session = s;
  $('session-finie').hidden = !s.ecranSeul;
  $('detail-exports').hidden = !peut('EXPORTER');
  majSeuils();
  majSeuilsService();
  majAlertesGlobales();
  if (!s.identifiant) return;
  $('session-nom').textContent = s.identifiant;
  $('session-role').textContent = { INFIRMIER: 'Infirmier', MEDECIN: 'Médecin' }[s.role] || '';
  $('session').hidden = false;
  $('compte-ouvrir').hidden = false;
}

function demander() {
  chargerSession();
  $('reconnexion-erreur').hidden = true;
  if (!$('reconnexion').open) $('reconnexion').showModal();
}

/** La réponse est une redirection : vers le tableau de bord si c'est accepté, sinon vers la page de connexion et son motif. */
async function reconnecter(evenement) {
  evenement.preventDefault();
  const formulaire = $('reconnexion-formulaire');
  const bouton = $('reconnexion-valider');
  let erreur = 'Le poste ne répond pas.';
  bouton.disabled = true;
  try {
    const r = await fetch('/api/connexion', {
      method: 'POST', credentials: 'same-origin', body: new URLSearchParams(new FormData(formulaire)),
    });
    const arrivee = new URL(r.url);
    if (arrivee.pathname === '/admin.html') { location.href = '/admin.html'; return; }   // un administrateur ne voit aucun patient
    if (r.ok) erreur = arrivee.pathname === '/' ? '' : ERREURS[arrivee.searchParams.get('erreur')] || 'Connexion refusée.';
  } catch (e) { console.warn('reconnexion impossible', e); } finally { bouton.disabled = false; }
  $('reconnexion-erreur').textContent = erreur;
  $('reconnexion-erreur').hidden = !erreur;
  formulaire.elements.motdepasse.value = '';
  if (erreur) { formulaire.elements.motdepasse.focus(); return; }
  $('reconnexion').close();
  connecter();   // le flux ouvert dépend encore de l'ancienne session
  await chargerSession();
  annoncer('annonce-info', 'Session rouverte');
}

export function surveillerSession() {
  chargerSession();
  setInterval(async () => {
    const s = await lireJson('/api/session');
    if (s && Boolean(s.ecranSeul) !== Boolean(etat.session.ecranSeul)) chargerSession();
  }, VERIFICATION_MS);
  document.addEventListener('medmon:reconnexion', demander);
  $('session-rouvrir').addEventListener('click', demander);
  $('reconnexion-annuler').addEventListener('click', () => $('reconnexion').close());
  $('reconnexion').addEventListener('close', () => $('reconnexion-formulaire').reset());
  $('reconnexion-formulaire').addEventListener('submit', reconnecter);
}
