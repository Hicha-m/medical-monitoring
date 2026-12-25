/*
 * MedMon · tableau de bord du poste de surveillance (HTML + JS vanilla, sans dépendance). Point d'entrée de la page.
 *
 * Ce fichier branche les boutons, change de vue et démarre. Le reste est dans tableau/, un fichier par sujet :
 *   flux.js     reçoit les événements du poste        →  mesures.js, alertes.js, sejours.js, seuils.js
 *               qui mettent à jour                    →  etat.js
 *   rendu.js    redessine ce qui a changé             →  cartes.js, bandeau.js, journal.js, detail.js, son.js
 *   Outils partagés : commun.js, formats.js, reseau.js, services.js, courbes.js, graphe.js, debit.js.
 *
 * Routes utilisées :
 *   - /events (SSE)            : événements « mesure », « mesures » (lot) et « alerte » en temps réel ;
 *   - /api/seuils/service      : seuils de tout le service, réglables par un médecin (« /regler », « /effet ») ;
 *   - /api/alertes/recentes    : alertes des dernières 24 h (journal, resynchronisation) ;
 *   - /api/liaison             : mesures reçues et perdues par le moniteur d'un patient (vue détail) ;
 *   - /api/historique          : mesures d'un patient (courbes, vue détail) ;
 *   - /api/sejours             : patients hospitalisés (identité, motif, seuils adaptés à leur pathologie),
 *                                tenus à jour par les événements « sejour » (admission) et « sortie » ;
 *   - /api/acquittements       : alertes déjà prises en compte (partagé entre tous les écrans, événement « acquittement ») ;
 *   - /api/escalades           : alertes restées sans réponse (événement « escalade ») : rappel, puis appel du médecin ;
 *   - /api/tendance            : résumés (min, max, moyenne) pour les courbes longues de la vue détail ;
 *   - /api/session             : soignant connecté, son rôle et ses droits ;
 *   - /api/lits/refus, /api/moniteurs : lits à vérifier (événement « lits ») et état des moniteurs (moniteurs.js) ;
 *   - /api/seuils/patient      : réglage des seuils d'un patient (médecin) ; tous les écrans le reçoivent par « sejour » ;
 *   - /api/ondes               : courbes ECG et pouls du patient dont le dossier est ouvert (ondes.js) ;
 *   - /api/export/bilan        : bilan du séjour en PDF (médecin).
 * Tout est générique par type de paramètre : libellé et unité viennent des événements.
 */
import { $, annoncer } from './tableau/commun.js';
import { duree, fmtDate, fmtHeure } from './tableau/formats.js';
import { lireJson, poster } from './tableau/reseau.js';
import { chambres, detail, etat, peut } from './tableau/etat.js';
import { dansService, nomService, noterService, plusieursServices, serviceCourt } from './tableau/services.js';
import { acquitter } from './tableau/alertes.js';
import { boucleRendu, majAlertesGlobales, planifierRedessin, statsRendu } from './tableau/rendu.js';
import { majSon } from './tableau/son.js';
import { changerFiltre, majEtatCarte } from './tableau/cartes.js';
import { basculerBandeau, majAppelMedecin, majIndicateurs, majUrgence, urgence } from './tableau/bandeau.js';
import { changerFiltreJournal, majJournal } from './tableau/journal.js';
import {
  acquitterDetail, chargerLiaison, chargerSeriesDetail, fermerDetail, majDetailAlertes, ouvrirDetail,
} from './tableau/detail.js';
import { majSeuils, majSeuilsService } from './tableau/seuils.js';
import { chargerDossiers, chercherSortis } from './tableau/sortis.js';
import { demarrerFlux } from './tableau/flux.js';

window.medmonRendu = statsRendu;

async function chargerSession() {
  const s = await lireJson('/api/session');
  const bloc = $('session');
  etat.session = s || {};
  $('detail-exports').hidden = !peut('EXPORTER');
  majSeuils();
  majSeuilsService();
  majAlertesGlobales();
  if (!bloc || !s || !s.identifiant) return;
  $('session-nom').textContent = s.identifiant;
  $('session-role').textContent = { INFIRMIER: 'Infirmier', MEDECIN: 'Médecin' }[s.role] || '';
  bloc.hidden = false;
  $('compte-ouvrir').hidden = false;
}

// ------------------------------------------------------------------ navigation
const TITRES_VUES = { ensemble: 'Patients', journal: 'Journal des alertes', dossiers: 'Patients sortis', moniteurs: 'Moniteurs', 'seuils-service': 'Seuils du service' };

function changerVue(nouvelle) {
  etat.vue = TITRES_VUES[nouvelle] ? nouvelle : 'ensemble';
  $('vue-ensemble').hidden = etat.vue !== 'ensemble';
  $('vue-journal').hidden = etat.vue !== 'journal';
  $('vue-dossiers').hidden = etat.vue !== 'dossiers';
  $('vue-seuils-service').hidden = etat.vue !== 'seuils-service';
  $('vue-moniteurs').hidden = etat.vue !== 'moniteurs';
  MedmonMoniteurs.montrer(etat.vue === 'moniteurs');
  if (etat.vue === 'seuils-service') majSeuilsService();
  $('filtres').hidden = etat.vue !== 'ensemble';
  $('filtres-service').hidden = etat.vue === 'seuils-service' || !plusieursServices();
  $('filtres-journal').hidden = etat.vue !== 'journal';
  $('recherche-bloc').hidden = etat.vue !== 'dossiers';
  ouvrirCompte(false);
  $('titre-vue').textContent = TITRES_VUES[etat.vue];
  if (etat.vue === 'dossiers') chargerDossiers();
  for (const a of document.querySelectorAll('.menu a')) {
    if (a.dataset.vue === etat.vue) a.setAttribute('aria-current', 'page'); else a.removeAttribute('aria-current');
  }
  if (etat.vue === 'journal') majJournal();
}

/** Sur un téléphone, le compte et la déconnexion s'ouvrent au-dessus de la barre du bas. */
function ouvrirCompte(ouvert) {
  $('session').classList.toggle('ouvert', ouvert);
  $('compte-ouvrir').setAttribute('aria-expanded', String(ouvert));
}

// ------------------------------------------------------------------ horloge (1 s)
function tic() {
  const maintenant = new Date();
  $('horloge').textContent = fmtHeure.format(maintenant);
  $('date-jour').textContent = fmtDate.format(maintenant);
  for (const c of chambres.values()) majEtatCarte(c);
  for (const el of document.querySelectorAll('#liste-alertes .duree')) el.textContent = duree(Date.now() - Number(el.dataset.debut));
  majAppelMedecin();
  if (urgence) majUrgence([urgence]);
  majIndicateurs();
  if (detail.chambre) { majDetailAlertes(); }
  if (etat.vue === 'journal') majJournal();
}

// ------------------------------------------------------------------ démarrage
for (const a of document.querySelectorAll('.menu a')) {
  a.addEventListener('click', () => changerVue(a.dataset.vue));
}
window.addEventListener('hashchange', () => changerVue(location.hash.slice(1)));
for (const b of document.querySelectorAll('#filtres button')) b.addEventListener('click', () => changerFiltre(b.dataset.filtre));
for (const b of document.querySelectorAll('#detail-plages button')) {
  b.addEventListener('click', () => {
    detail.minutes = Number(b.dataset.minutes);
    for (const x of document.querySelectorAll('#detail-plages button')) x.setAttribute('aria-pressed', String(x === b));
    chargerSeriesDetail();
  });
}
for (const b of document.querySelectorAll('#filtres-journal button')) {
  b.addEventListener('click', () => changerFiltreJournal(b.dataset.journal));
}
$('recherche').addEventListener('input', () => { if (!$('bilan').hidden) chargerDossiers(); else chercherSortis(); });
$('compte-ouvrir').addEventListener('click', () => ouvrirCompte(!$('session').classList.contains('ouvert')));
$('urgence-ouvrir').addEventListener('click', () => { if (urgence) ouvrirDetail(urgence.chambre); });
// Une alerte plus urgente peut prendre la place entre l'appui et le relâchement : on acquitte celle qui a été visée.
let visee = null;
$('urgence-acquitter').addEventListener('pointerdown', () => { visee = urgence; });
$('urgence-acquitter').addEventListener('click', () => {
  const a = visee || urgence;
  visee = null;
  if (a) acquitter([a], a.chambre);
});
$('aller-seuils').addEventListener('click', () => $('seuils').scrollIntoView());
$('detail-fermer').addEventListener('click', fermerDetail);
$('revoir-fermer').addEventListener('click', () => $('revoir').close());
$('revoir').addEventListener('click', (e) => { if (e.target === $('revoir')) $('revoir').close(); });
$('bilan-retour').addEventListener('click', chargerDossiers);
$('voile').addEventListener('click', fermerDetail);
$('detail-acquitter').addEventListener('click', acquitterDetail);
document.addEventListener('keydown', (e) => { if (e.key === 'Escape') fermerDetail(); });
window.addEventListener('resize', () => planifierRedessin('detail'));

$('bandeau-plus').addEventListener('click', basculerBandeau);
$('appel-ouvrir').addEventListener('click', (e) => ouvrirDetail(e.currentTarget.dataset.chambre));

// La navigation latérale commence sous l'en-tête, dont la hauteur change quand la barre d'alerte apparaît.
if ('ResizeObserver' in window) {
  const haut = document.querySelector('.haut');
  new ResizeObserver(() => document.documentElement.style.setProperty('--haut', `${haut.offsetHeight}px`)).observe(haut);
}

MedmonMoniteurs.brancher({ lireJson, poster, annoncer, dansService, noterService,
  suffixeService: (code) => (plusieursServices() && code ? ` ${serviceCourt(code)}` : ''),
  lieuLong: (r) => `${plusieursServices() ? `${nomService(r.unite)}, chambre` : 'Chambre'} ${r.chambre}` });
changerVue(location.hash.slice(1));
tic();
setInterval(tic, 1000);
setInterval(() => { if (detail.chambre && !document.hidden) chargerLiaison(); }, 5000);
requestAnimationFrame(boucleRendu);
chargerSession();
const photo = demarrerFlux();
photo.finally(() => MedmonMoniteurs.charger());   // service des lits vides
photo.finally(() => majSon(true));   // l'état trouvé en arrivant ; ensuite, toute nouvelle alerte sonne
