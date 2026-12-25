/*
 * Dossier ouvert d'un patient : valeurs, grande courbe, alertes en cours, identité et parcours.
 */
import { $, couleurType, infoType } from './commun.js';
import { abreviation, duree, fmtDateHeure, fmtHeure, fmtJour, nombre, valeurAffichee } from './formats.js';
import { lireJson, urlBilanPdf } from './reseau.js';
import { acquittees, alertes, chambres, detail, sejours, seuilDe } from './etat.js';
import { nomService, plusieursServices, serviceDeChambre } from './services.js';
import {
  acquittementDemande, acquitter, activeDe, activesDe, classesAlerte, ESCALADE_MEDECIN, libelleNiveau, marqueGravite,
  niveauEscalade, texteAcquittement,
} from './alertes.js';
import { preparer, tracerSerie } from './courbes.js';
import { planifierRedessin } from './rendu.js';
import { marquerAlerte, retardCourbe, textePlage } from './cartes.js';
import { CIBLE_PATIENT, majEssai, majSeuils, oublierReglagePatient, reglage } from './seuils.js';

const ondes = window.MedmonOndes.creer({ ecg: $('onde-ecg'), pouls: $('onde-pouls') });

export function ouvrirDetail(chambre) {
  const c = chambres.get(chambre);
  if (!c) return;
  detail.retourFocus = document.activeElement;
  detail.chambre = chambre;
  detail.series = new Map();
  $('detail-chambre').textContent = plusieursServices() && serviceDeChambre.has(chambre) ? `${chambre} · ${nomService(serviceDeChambre.get(chambre))}` : chambre;
  majDossier();
  $('export-fhir').href = `/fhir/Patient/${encodeURIComponent(c.patientId)}/$everything`;
  $('export-hl7').href = `/hl7/oru?patient=${encodeURIComponent(c.patientId)}`;
  $('export-fhir').download = `fhir-${c.patientId}.json`;
  $('export-hl7').download = `oru-${c.patientId}.hl7`;
  $('export-pdf').hidden = !sejours.has(c.patientId);
  $('export-pdf').href = urlBilanPdf(sejours.get(c.patientId)?.sejour);
  $('voile').hidden = false;
  $('detail').hidden = false;
  $('detail-fermer').focus();
  ondes.ouvrir(c.patientId);
  construireTuiles(c);
  oublierReglagePatient();
  majSeuils();
  majDetailAlertes();
  $('detail-liaison').hidden = true;
  chargerLiaison();
  chargerSeriesDetail();
}

/** Mesures perdues entre le moniteur et le poste (trous dans les numéros de séquence), relues tant que le détail est ouvert. */
export async function chargerLiaison() {
  const c = chambres.get(detail.chambre);
  if (!c) return;
  const l = await lireJson(`/api/liaison?patient=${encodeURIComponent(c.patientId)}`);
  if (chambres.get(detail.chambre) !== c) return;
  const zone = $('detail-liaison');
  zone.hidden = !l;
  if (!l) return;
  const pourcent = 100 * l.perdues / (l.perdues + l.recues);
  const part = pourcent < 0.1 ? 'moins de 0,1' : nombre(pourcent, 1);
  zone.classList.toggle('pertes', l.perdues > 0);
  zone.textContent = l.perdues
    ? `${l.perdues.toLocaleString('fr-FR')} mesure${l.perdues > 1 ? 's' : ''} perdue${l.perdues > 1 ? 's' : ''} (${part} %), dernière perte à ${fmtHeure.format(l.dernierePerte)}`
    : 'Aucune mesure perdue';
}

export function fermerDetail() {
  if (!detail.chambre) return;
  detail.chambre = null;
  oublierReglagePatient();
  $('voile').hidden = true;
  $('detail').hidden = true;
  ondes.fermer();
  if (detail.retourFocus && document.contains(detail.retourFocus)) detail.retourFocus.focus();
}

function construireTuiles(c) {
  const conteneur = $('detail-valeurs');
  const types = [...c.parametres.values()].sort((a, b) => infoType(a.type).ordre - infoType(b.type).ordre);
  if (!detail.type || !c.parametres.has(detail.type)) detail.type = types[0]?.type;
  conteneur.replaceChildren(...types.map((p) => {
    // Chaque case choisit la courbe affichée en dessous.
    const t = document.createElement('button');
    t.type = 'button';
    t.className = 'tuile';
    t.style.setProperty('--couleur-param', couleurType(p.type));
    t.dataset.type = p.type;
    t.setAttribute('aria-pressed', String(p.type === detail.type));
    t.addEventListener('click', () => {
      detail.type = p.type;
      for (const x of conteneur.children) x.setAttribute('aria-pressed', String(x.dataset.type === p.type));
      planifierRedessin('detail');
    });
    t.innerHTML = '<p class="lecture-entete"><span class="libelle"></span><span class="unite"></span></p><p class="valeur"></p><p class="plage"></p>';
    t.querySelector('.libelle').textContent = infoType(p.type).nom || p.libelle;
    t.title = p.libelle;
    t.querySelector('.unite').textContent = p.unite;
    return t;
  }));
  majPlagesDetail();
  majValeursDetail();
}

export function majPlagesDetail() {
  const c = chambres.get(detail.chambre);
  if (!c) return;
  for (const t of $('detail-valeurs').children) {
    const plage = textePlage(c.patientId, t.dataset.type);
    t.querySelector('.plage').textContent = plage && `Seuils ${plage}`;
  }
}

export function majValeursDetail() {
  const c = chambres.get(detail.chambre);
  if (!c) return;
  for (const t of $('detail-valeurs').children) {
    const p = c.parametres.get(t.dataset.type);
    const a = activeDe(c.patientId, t.dataset.type);
    if (reglage?.cible === CIBLE_PATIENT && reglage.type === t.dataset.type) majEssai();
    t.querySelector('.valeur').textContent = p?.points.length ? valeurAffichee(p.points.at(-1).v, p.type) : '—';
    marquerAlerte(t, a);
  }
}

export function majDetailAlertes() {
  const c = chambres.get(detail.chambre);
  if (!c) return;
  const actives = activesDe(c.patientId);
  const bloc = $('detail-alerte');
  const a = actives.find((x) => !acquittees.has(x.id)) || actives[0];
  bloc.hidden = !a;
  if (a) {
    bloc.className = `detail-alerte ${classesAlerte(a)}`;
    $('detail-alerte-titre').textContent = a.niveau === 'SIGNAL_PERDU'
        ? `Signal perdu · ${a.libelle || a.type}` : `Alerte ${libelleNiveau(a).toLowerCase()} · ${a.libelle || a.type}`;
    $('detail-alerte-texte').textContent = (a.niveau === 'SIGNAL_PERDU'
        ? `Plus aucune mesure depuis ${fmtHeure.format(a.debut)} (dernière valeur ${valeurAffichee(a.valeurDeclenchement, a.type)} ${a.unite || ''}), depuis ${duree(Date.now() - a.debut)}`
        : `Déclenchée à ${fmtHeure.format(a.debut)} à ${valeurAffichee(a.valeurDeclenchement, a.type)} ${a.unite || ''}, en cours depuis ${duree(Date.now() - a.debut)}`)
        + (acquittees.has(a.id) ? ` · ${texteAcquittement(a.id)}` : '')
        + (niveauEscalade(a) === ESCALADE_MEDECIN ? ' · médecin appelé' : niveauEscalade(a) ? ' · sans réponse, rappel envoyé' : '');
    const bouton = $('detail-acquitter');
    const deja = actives.every((x) => acquittees.has(x.id));
    const envoi = !deja && actives.every((x) => acquittees.has(x.id) || acquittementDemande(x));
    bouton.disabled = deja || envoi;
    bouton.textContent = deja ? 'Acquittée' : envoi ? 'Envoi…' : 'Acquitter';
  }
  const liste = [...alertes.values()].filter((x) => x.patientId === c.patientId).sort((x, y) => y.debut - x.debut);
  const ul = $('detail-alertes');
  if (!liste.length) {
    const li = document.createElement('li'); li.className = 'aucune'; li.textContent = 'Aucune alerte sur les dernières 24 heures.';
    ul.replaceChildren(li);
  } else {
    ul.replaceChildren(...liste.map((x) => {
      const li = document.createElement('li');
      li.innerHTML = '<span class="heure"></span><span class="pilule"></span><span class="quoi"></span><span class="fin"></span>';
      li.querySelector('.heure').textContent = fmtHeure.format(x.debut);
      li.querySelector('.pilule').className = `pilule ${classesAlerte(x)}`;
      li.querySelector('.pilule').textContent = `${marqueGravite(x)} ${libelleNiveau(x)}`;
      li.querySelector('.quoi').textContent = `${abreviation(x.type, x.libelle)} ${valeurAffichee(x.valeurDeclenchement, x.type)} ${x.unite || ''}`;
      li.querySelector('.fin').textContent = x.fin == null ? `en cours · ${duree(Date.now() - x.debut)}` : `durée ${duree(x.fin - x.debut)}`;
      return li;
    }));
  }
  majValeursDetail();
  planifierRedessin('detail');
}

export async function chargerSeriesDetail() {
  const c = chambres.get(detail.chambre);
  if (!c) return;
  const chambreDemandee = detail.chambre, minutes = detail.minutes;
  const patient = encodeURIComponent(c.patientId);
  // Un point toutes les 5 min sur 24 h, toutes les heures sur 7 jours : au plus 360 points par courbe.
  const pas = minutes > 1440 ? 60 : minutes > 360 ? 5 : 1;
  // Toutes les requêtes partent ensemble (P-05) : avant, elles s'enchaînaient (6 à 12 allers-retours
  // à l'ouverture du détail, soit ≈ 1 à 2 s à 150 ms de latence).
  const series = await Promise.all([...c.parametres.values()].map(async (p) => {
    // Mesures brutes pour les 10 dernières minutes ; au-delà, résumés par minute (les brutes anciennes sont
    // purgées par le budget de stockage, et les relire toutes coûterait cher à la base).
    const [brutes, resumes] = await Promise.all([
      lireJson(`/api/historique?patient=${patient}&type=${p.type}&minutes=${Math.min(minutes, 10)}`),
      minutes > 10 ? lireJson(`/api/tendance?patient=${patient}&type=${p.type}&heures=${Math.ceil(minutes / 60)}&pas=${pas}`) : null,
    ]);
    let points = (brutes || []).map((m) => ({ t: m.horodatage, v: m.valeur }));
    if (minutes > 10) {
      // Un résumé large (pas de 5 min ou 1 h) contient déjà les dernières minutes : on ne garde que la dernière mesure.
      if (pas > 1) points = points.slice(-1);
      const debutBrutes = points.length ? points[0].t : Infinity;
      const largeur = pas * 60000, depuis = Date.now() - minutes * 60000;
      const anciens = (resumes || []).filter((a) => a.minute + largeur > depuis && (pas > 1 || a.minute + largeur <= debutBrutes))
          .map((a) => ({ t: Math.min(a.minute + largeur / 2, debutBrutes - 1), v: a.moyenne, min: a.min, max: a.max }));
      points = anciens.concat(points);
    }
    return { type: p.type, unite: p.unite, points };
  }));
  if (detail.chambre !== chambreDemandee || detail.minutes !== minutes) return;   // l'utilisateur a changé d'avis
  for (const s of series) detail.series.set(s.type, s);
  planifierRedessin('detail');
}

export function dessinerDetail(avecStats = true) {
  const c = chambres.get(detail.chambre);
  if (!c) return;
  const type = c.parametres.has(detail.type) ? detail.type : [...c.parametres.keys()][0];
  const serie = detail.series.get(type);
  const canvas = $('detail-canvas');
  if (!serie) { preparer(canvas); return; }
  const p = c.parametres.get(type);
  const continu = detail.minutes <= 10;
  const fin = Date.now() - (continu ? retardCourbe(p) : 0), debutPeriode = fin - detail.minutes * 60000;
  // Si l'historique est plus court que la période choisie, on cadre sur les données disponibles
  // (au moins 1 minute) plutôt que d'écraser la courbe contre le bord droit.
  const premier = serie.points.find((p) => p.t >= debutPeriode)?.t;
  const debut = premier ? Math.max(debutPeriode, Math.min(premier - 5000, fin - 60000)) : debutPeriode;
  const periodes = [...alertes.values()].filter((a) => a.patientId === c.patientId && a.type === serie.type);
  tracerSerie(canvas, {
    type: serie.type, points: serie.points, debut, fin, axes: true, periodesAlerte: periodes,
    couleurLigne: couleurType(serie.type), tRendu: continu ? fin : null, seuil: seuilDe(c.patientId, serie.type),
    bande: detail.minutes > 10,
  });
  $('legende-bande').hidden = detail.minutes <= 10;
  if (!avecStats) return;
  // Statistiques sur la période affichée ; un résumé compte par son minimum et son maximum, pas par sa moyenne.
  const vus = serie.points.filter((p) => p.t >= debutPeriode);
  const s = seuilDe(c.patientId, serie.type);
  const hors = s ? vus.filter((p) => (p.min ?? p.v) < s.min || (p.max ?? p.v) > s.max).length : 0;
  const stats = vus.length ? [
    ['Minimum', `${valeurAffichee(Math.min(...vus.map((p) => p.min ?? p.v)), serie.type)} ${serie.unite}`],
    ['Maximum', `${valeurAffichee(Math.max(...vus.map((p) => p.max ?? p.v)), serie.type)} ${serie.unite}`],
    ['Moyenne', `${nombre(vus.reduce((a, p) => a + p.v, 0) / vus.length, 1)} ${serie.unite}`],
    [detail.minutes > 10 ? 'Temps avec un écart' : 'Hors plage', `${nombre((hors / vus.length) * 100, 0)} %`],
  ] : [['Mesures', 'aucune sur la période']];
  $('detail-stats').replaceChildren(...stats.map(([dt, dd]) => {
    const div = document.createElement('div');
    const t = document.createElement('dt'); t.textContent = dt;
    const d = document.createElement('dd'); d.textContent = dd;
    div.append(t, d);
    return div;
  }));
}

export function acquitterDetail() {
  const c = chambres.get(detail.chambre);
  if (c) acquitter(activesDe(c.patientId), c.chambre);
}

/** Dossier du patient dans la vue détail : identité, séjour, antécédents, personne à prévenir. */
export function majDossier() {
  const c = chambres.get(detail.chambre);
  const zone = $('detail-dossier');
  if (!c || !zone) return;
  const s = sejours.get(c.patientId);
  if (!s) {
    $('detail-titre').textContent = 'Patient non identifié';
    $('detail-appareil').textContent = `IPP ${c.patientId || '—'} · appareil ${c.appareilId || '—'} · aucune admission reçue du SIH`;
    zone.hidden = true;
    return;
  }
  zone.hidden = false;
  $('detail-titre').textContent = `${s.nom.toLocaleUpperCase('fr-FR')} ${s.prenom}`;
  const ne = s.sexe === 'F' ? 'Née' : 'Né';
  $('detail-appareil').textContent = `${ne} le ${fmtJour.format(new Date(s.naissance))} (${s.age} ans) · IPP ${s.patientId} · appareil ${c.appareilId || s.appareilId || '—'}`;
  const jours = Math.floor((Date.now() - s.admission) / 86400000);
  const lignes = [
    ['Motif', s.motif, s.seuilsAdaptes ? 'Seuils d\'alerte adaptés à cette pathologie' : null],
    ['Séjour', `J${jours} · admis le ${fmtDateHeure.format(s.admission)} (${s.modeEntree || '—'})`],
    ['Sortie prévue', s.sortiePrevue ? fmtDateHeure.format(s.sortiePrevue) : '—'],
    ['Médecin', `${s.medecin || '—'} · ${s.specialite}`],
    ['Allergies', s.allergies, s.allergies && s.allergies !== 'Aucune connue' ? 'allergie' : null],
    ['Antécédents', s.antecedents],
    ['Traitement', s.traitement],
    ['Mensurations', `${s.tailleCm} cm · ${nombre(s.poidsKg, 1)} kg · groupe ${s.groupeSanguin}`],
    ['Personne à prévenir', `${s.personnePrevenir} (${s.lienPrevenir}) · ${s.telephonePrevenir}`],
    ['Médecin traitant', s.medecinTraitant],
    ['Adresse', `${s.adresse} · ${s.telephone}`],
    ['Sécurité sociale', s.nir ? s.nir.replace(/^(\d)(\d{2})(\d{2})(\d{2})(\d{3})(\d{3})(\d{2})$/, '$1 $2 $3 $4 $5 $6 $7') : '—'],
  ];
  chargerParcours(s);
  $('detail-identite').replaceChildren(...lignes.map(([dt, dd, note]) => {
    const div = document.createElement('div');
    const t = document.createElement('dt'); t.textContent = dt;
    const d = document.createElement('dd'); d.textContent = dd || '—';
    if (note === 'allergie') div.className = 'allergie';
    else if (note) { const n = document.createElement('span'); n.className = 'note'; n.textContent = note; d.append(n); }
    div.append(t, d);
    return div;
  }));
}

/** Services et chambres successifs, ajoutés au dossier seulement si le patient a changé de place. */
async function chargerParcours(s) {
  const liste = await lireJson(`/api/sejours/mouvements?sejour=${encodeURIComponent(s.sejour)}`);
  const c = chambres.get(detail.chambre);
  if (!liste || liste.length < 2 || !c || c.patientId !== s.patientId) return;
  $('detail-identite').querySelector('.parcours')?.remove();
  const div = document.createElement('div');
  div.className = 'parcours';
  const t = document.createElement('dt'); t.textContent = 'Parcours';
  const d = document.createElement('dd');
  d.textContent = liste.map((m) => `${nomService(m.unite)} ch. ${m.chambre} (${fmtDateHeure.format(m.debut)})`).join(' → ');
  div.append(t, d);
  $('detail-identite').append(div);
}
