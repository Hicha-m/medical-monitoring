/*
 * Haut de l'écran : alerte la plus urgente, appel du médecin, bandeau des autres alertes, indicateurs.
 */
import { $, SILENCE_MS } from './commun.js';
import { abreviation, duree, valeurAffichee } from './formats.js';
import { acquittees, chambres, etat, sejours } from './etat.js';
import { chambreAffichee, lieu } from './services.js';
import {
  acquittementDemande, classesAlerte, ESCALADE_MEDECIN, estClinique, estCritique, libelleNiveau, marqueGravite,
  niveauEscalade, rang, texteAcquittement, toutesActives,
} from './alertes.js';
import { sparkline } from './courbes.js';
import { debit, parSeconde, tournerSeaux, tournerSecondes } from './debit.js';
import { ouvrirDetail } from './detail.js';

/**
 * Barre rouge, jaune ou bleue sous l'en-tête, dans toutes les vues : l'alerte la plus urgente que personne n'a prise en
 * compte. La retire de la liste : le bandeau ne montre que les autres. Si le médecin est appelé, sa barre la remplace.
 */
export let urgence = null;

export function majUrgence(actives) {
  const a = actives[0] && !acquittees.has(actives[0].id) ? actives.shift() : null;
  urgence = a;
  const appele = a && niveauEscalade(a) === ESCALADE_MEDECIN;
  $('urgence').hidden = !a || appele;
  if (!a) return;
  const s = sejours.get(a.patientId);
  $('urgence').className = `urgence ${classesAlerte(a)}`;
  $('urgence-marque').textContent = marqueGravite(a);
  $('urgence-titre').textContent = a.niveau === 'SIGNAL_PERDU' ? `${abreviation(a.type, a.libelle)} : signal perdu`
      : `${abreviation(a.type, a.libelle)} ${a.niveau === 'HAUTE' ? 'trop haute' : 'trop basse'} : ${valeurAffichee(a.valeurDeclenchement, a.type)} ${a.unite || ''}`;
  $('urgence-detail').textContent = `${lieu(a.chambre)}${s ? ` · ${s.nom.toLocaleUpperCase('fr-FR')} ${s.prenom}` : ''} · depuis ${
    duree(Date.now() - a.debut)}${niveauEscalade(a) ? ' · sans réponse' : ''}`;
  $('urgence-acquitter').disabled = acquittementDemande(a);
  $('urgence-acquitter').textContent = acquittementDemande(a) ? 'Envoi…' : 'Acquitter';
}

/**
 * Alertes affichées dans le bandeau replié (P-07) : à 170 patients, 69 alertes occupaient tout le premier écran et
 * cachaient les patients. Les plus urgentes d'abord ; le reste derrière un bouton, dans une zone qui défile.
 */
const BANDEAU_MAX = matchMedia('(max-width: 640px)').matches ? 2 : 8;   // un téléphone n'affiche qu'une puce par ligne
let bandeauDeplie = false;

export function basculerBandeau() { bandeauDeplie = !bandeauDeplie; majBandeau(); }

export function majBandeau() {
  const actives = toutesActives().map((a) => [rang(a), a]).sort((x, y) => x[0] - y[0] || x[1].debut - y[1].debut).map((x) => x[1]);
  const total = actives.length;
  majUrgence(actives);
  const bandeau = $('bandeau');
  bandeau.hidden = actives.length === 0;
  const critiques = actives.filter((a) => estCritique(a) && !acquittees.has(a.id)).length;
  const pluriel = actives.length > 1 ? 's' : '';
  $('bandeau-titre').textContent = `${actives.length} ${actives.length < total ? `autre${pluriel} ` : ''}alerte${pluriel} en cours`
      + (critiques ? `, dont ${critiques} critique${critiques > 1 ? 's' : ''}` : '');
  // Une seule en trop ne vaut pas un bouton.
  const replie = !bandeauDeplie && actives.length > BANDEAU_MAX + 1;
  const visibles = replie ? actives.slice(0, BANDEAU_MAX) : actives;
  const plus = $('bandeau-plus');
  plus.hidden = actives.length <= BANDEAU_MAX + 1;
  plus.textContent = replie ? `+ ${actives.length - BANDEAU_MAX} autres` : 'Réduire';
  plus.setAttribute('aria-expanded', String(!replie));
  const liste = $('liste-alertes');
  $('bandeau').classList.toggle('nombreuses', !plus.hidden);
  liste.classList.toggle('depliee', !replie && actives.length > BANDEAU_MAX + 1);
  const defilement = liste.scrollTop;
  liste.replaceChildren(...visibles.map((a) => {
    const li = document.createElement('li');
    const b = document.createElement('button');
    const escalade = niveauEscalade(a);
    b.type = 'button';
    b.className = `${classesAlerte(a)}${acquittees.has(a.id) ? ' acquittee' : ''}${escalade ? ' escaladee' : ''}`;
    if (acquittees.has(a.id)) b.title = texteAcquittement(a.id);
    b.dataset.chambre = a.chambre;
    b.innerHTML = '<span class="niveau pilule"></span><span class="quoi"></span><span class="sans-reponse"></span><span class="duree"></span>';
    b.querySelector('.niveau').textContent = `${marqueGravite(a)} ${libelleNiveau(a)}`;
    b.querySelector('.quoi').textContent = a.niveau === 'SIGNAL_PERDU'
        ? `${lieu(a.chambre)} · ${abreviation(a.type, a.libelle)} · aucune mesure`
        : `${lieu(a.chambre)} · ${abreviation(a.type, a.libelle)} ${valeurAffichee(a.valeurDeclenchement, a.type)} ${a.unite || ''}`;
    b.querySelector('.sans-reponse').textContent = escalade === ESCALADE_MEDECIN ? 'médecin appelé' : escalade ? 'sans réponse' : '';
    b.querySelector('.duree').dataset.debut = a.debut;
    b.querySelector('.duree').textContent = duree(Date.now() - a.debut);
    b.addEventListener('click', () => ouvrirDetail(a.chambre));
    li.appendChild(b);
    return li;
  }));
  liste.scrollTop = defilement;
}

/** Bandeau d'appel : la plus ancienne alerte arrivée au niveau « médecin », avec de quoi agir tout de suite. */
export function majAppelMedecin() {
  const appels = toutesActives().filter((a) => niveauEscalade(a) === ESCALADE_MEDECIN);
  const bloc = $('appel-medecin');
  bloc.hidden = appels.length === 0;
  if (!appels.length) return;
  const a = appels[0];
  const s = sejours.get(a.patientId);
  $('appel-titre').textContent = etat.session.role === 'MEDECIN' ? 'Vous êtes appelé' : 'Médecin appelé';
  $('appel-texte').textContent = `${lieu(a.chambre)}${s ? ` · ${s.nom.toLocaleUpperCase('fr-FR')} ${s.prenom}` : ''} · ${
    libelleNiveau(a).toLowerCase()} · ${a.niveau === 'SIGNAL_PERDU' ? `${abreviation(a.type, a.libelle)} aucune mesure`
    : `${abreviation(a.type, a.libelle)} ${valeurAffichee(a.valeurDeclenchement, a.type)} ${a.unite || ''}`} · sans réponse depuis ${
    duree(Date.now() - a.debut)}${s?.medecin ? ` · ${s.medecin}` : ''}${appels.length > 1 ? ` · et ${appels.length - 1} autre${appels.length > 2 ? 's' : ''}` : ''}`;
  $('appel-ouvrir').dataset.chambre = a.chambre;
}

export function majBadge() {
  const n = toutesActives().filter((a) => !acquittees.has(a.id)).length;
  const badge = $('badge-alertes');
  badge.hidden = n === 0;
  badge.textContent = n;
  document.title = n ? `(${n}) MedMon · Poste de surveillance` : 'MedMon · Poste de surveillance';
}

export function majIndicateurs() {
  const toutes = [...chambres.values()].filter((c) => chambreAffichee(c.chambre));
  const total = toutes.length;
  const enLigne = toutes.filter((c) => Date.now() - c.derniere <= SILENCE_MS).length;
  const actives = toutesActives();
  const critiques = actives.filter(estCritique).length;
  const signaux = actives.filter((a) => !estClinique(a)).length;
  const avertissements = actives.length - critiques - signaux;
  const enAlerte = new Set(actives.map((a) => a.chambre).filter(chambreAffichee)).size;

  $('kpi-patients').textContent = total;
  $('kpi-patients-detail').textContent = total ? `${total - enAlerte} stables · ${enAlerte} en alerte` : 'En attente des appareils';
  $('kpi-alertes').textContent = actives.length;
  $('kpi-alertes-bloc').classList.toggle('actif', actives.length > 0);
  for (const [nom, n] of [['critique', critiques], ['avertissement', avertissements], ['signal', signaux]]) $(`rep-${nom}`).style.flexGrow = n;
  $('kpi-critiques').textContent = critiques;
  $('kpi-avertissements').textContent = avertissements;
  $('kpi-signaux').textContent = signaux;
  for (const [nom, n] of [['alerte', actives.length], ['critique', critiques], ['avertissement', avertissements]]) {
    $(`kpi-${nom}s-nom`).textContent = n > 1 ? `${nom}s` : nom;
  }
  $('compte-tous').textContent = total;
  $('rep-normal').style.flexGrow = Math.max(0, total - enAlerte);
  $('kpi-appareils').textContent = enLigne;
  $('kpi-appareils-total').textContent = `/${total}`;
  $('kpi-jauge').style.width = total ? `${(enLigne / total) * 100}%` : '0';
  $('kpi-appareils-detail').textContent = total - enLigne ? `${total - enLigne} silencieux` : total ? 'Tous connectés' : '—';
  $('compte-alerte').textContent = enAlerte;
  $('compte-silence').textContent = total - enLigne;

  tournerSeaux();
  tournerSecondes();
  $('kpi-debit').textContent = parSeconde.cases.reduce((a, b) => a + b, 0);
  sparkline($('kpi-sparkline'), debit.seaux.slice(0, -1));
}
