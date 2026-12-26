/*
 * Appels au poste : lire une route JSON, envoyer une action. Une session fermée renvoie à la page de connexion ;
 * une session terminée dont l'écran reste ouvert demande le mot de passe sur place (ADR 0039, session.js).
 */

/** Le fuseau du navigateur : le serveur (en UTC dans un conteneur) écrirait sinon des heures décalées. */
export const urlBilanPdf = (sejour) => `/api/export/bilan?sejour=${encodeURIComponent(sejour || '')}&fuseau=${
  encodeURIComponent(Intl.DateTimeFormat().resolvedOptions().timeZone || '')}`;

/** Action envoyée au serveur. L'en-tête X-Medmon-Action prouve qu'elle vient de nos pages. null : à refaire une fois reconnecté. */
export async function poster(url, champs) {
  const r = await fetch(url, {
    method: 'POST', credentials: 'same-origin',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded', 'X-Medmon-Action': '1' },
    body: new URLSearchParams(champs).toString(),
  });
  if (r.status === 401) {
    const { ecranSeul } = await r.json().catch(() => ({}));
    if (ecranSeul) document.dispatchEvent(new Event('medmon:reconnexion')); else location.href = '/connexion.html';
    return null;
  }
  return r;
}

export async function lireJson(url) {
  try {
    const rep = await fetch(url, { cache: 'no-store' });
    if (rep.status === 401) { location.href = '/connexion.html'; return null; }   // session fermée
    return rep.ok ? await rep.json() : null;
  } catch (e) {
    console.warn('requête impossible', url, e);
    return null;
  }
}
