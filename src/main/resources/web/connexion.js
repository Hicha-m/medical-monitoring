// Affiche le motif d'un refus de connexion (?erreur=...), sans rien révéler sur l'existence du compte.
(() => {
  const messages = {
    identifiants: 'Identifiant ou mot de passe incorrect.',
    bloque: 'Trop de tentatives. Réessayez dans une minute.',
  };
  const code = new URLSearchParams(location.search).get('erreur');
  const el = document.getElementById('erreur');
  if (code && messages[code]) { el.textContent = messages[code]; el.hidden = false; }
})();
