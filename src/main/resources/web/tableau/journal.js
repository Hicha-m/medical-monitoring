/*
 * Vue « Journal des alertes » (24 h).
 */
import { $ } from './commun.js';
import { duree, fmtHeure, valeurAffichee } from './formats.js';
import { acquittees, alertes, nomCourt } from './etat.js';
import { chambreAffichee, plusieursServices, serviceCourt, serviceDeChambre } from './services.js';
import { classesAlerte, estActive, estCritique, libelleNiveau, marqueGravite, texteAcquittement } from './alertes.js';
import { ouvrirDetail } from './detail.js';
import { revoirAlerte } from './sortis.js';

let filtreJournal = 'toutes';

export function changerFiltreJournal(f) {
  filtreJournal = f;
  for (const b of document.querySelectorAll('#filtres-journal button')) b.setAttribute('aria-pressed', String(b.dataset.journal === f));
  majJournal();
}

export function majJournal() {
  const toutes = [...alertes.values()].filter((a) => chambreAffichee(a.chambre));
  const liste = toutes.filter((a) => (filtreJournal === 'cours' ? estActive(a) : filtreJournal === 'critiques' ? estCritique(a) : true))
      .sort((a, b) => b.debut - a.debut);
  const corps = $('journal-corps');
  corps.replaceChildren(...liste.map((a) => {
    const tr = document.createElement('tr');
    tr.tabIndex = 0;
    tr.dataset.chambre = a.chambre;
    const cellules = [
      [fmtHeure.format(a.debut), 'heure'],
      [plusieursServices() ? `${a.chambre} ${serviceCourt(serviceDeChambre.get(a.chambre))}`.trim() : a.chambre, ''],
      [nomCourt(a.patientId), ''],
      [a.libelle || a.type, ''],
      [null, 'niveau'],
      [`${valeurAffichee(a.valeurDeclenchement, a.type)} ${a.unite || ''}`, 'num'],
      [duree((a.fin ?? Date.now()) - a.debut), 'num'],
      [null, 'col-statut'],
    ];
    for (const [texte, classe] of cellules) {
      const td = document.createElement('td');
      if (classe) td.className = classe;
      if (classe === 'niveau') {
        const s = document.createElement('span'); s.className = `pilule ${classesAlerte(a)}`; s.textContent = `${marqueGravite(a)} ${libelleNiveau(a)}`; td.appendChild(s);
      } else if (classe === 'col-statut') {
        const s = document.createElement('span');
        s.className = `statut ${a.fin == null ? 'active' : 'terminee'}`;
        s.textContent = a.fin == null ? (acquittees.has(a.id) ? `En cours · ${texteAcquittement(a.id)}` : 'En cours') : `Terminée à ${fmtHeure.format(a.fin)}`;
        td.appendChild(s);
        if (a.id != null) {
          const b = document.createElement('button');
          b.type = 'button';
          b.className = 'bouton-lien';
          b.textContent = 'Revoir';
          b.title = 'Mesures de 5 min avant à 5 min après le début';
          b.addEventListener('click', (e) => { e.stopPropagation(); revoirAlerte(a.id); });
          td.appendChild(b);
        }
      } else td.textContent = texte;
      tr.appendChild(td);
    }
    tr.addEventListener('click', () => ouvrirDetail(a.chambre));
    tr.addEventListener('keydown', (e) => { if (e.key === 'Enter') ouvrirDetail(a.chambre); });
    return tr;
  }));
  $('journal-vide').hidden = liste.length > 0;
  $('journal-vide').textContent = toutes.length ? 'Aucune alerte ne correspond à ce filtre.' : 'Aucune alerte sur les dernières 24 heures.';
  const actives = liste.filter(estActive).length;
  $('journal-resume').textContent = liste.length ? `${liste.length} alerte${liste.length > 1 ? 's' : ''}, dont ${actives} en cours` : '';
}
