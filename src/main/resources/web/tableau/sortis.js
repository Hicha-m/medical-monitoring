/*
 * Vue « Patients sortis » et bilan de séjour ; revoir une alerte passée (ADR 0018).
 */
import { $, infoType } from './commun.js';
import { duree, fmtDateHeure, instantMs, libelleType, valeurAffichee } from './formats.js';
import { lireJson, urlBilanPdf } from './reseau.js';
import { nomCourt, peut, seuilDe } from './etat.js';
import { dansService, plusieursServices, serviceCourt } from './services.js';
import { libelleNiveau } from './alertes.js';
import { blocGraphe, graphe } from './graphe.js';

export async function revoirAlerte(id) {
  const r = await lireJson(`/api/alertes/contexte?id=${encodeURIComponent(id)}`);
  if (!r) return;
  const a = r.alerte;
  const debutAlerte = instantMs(a.debut);
  $('revoir-surtitre').textContent = `Chambre ${a.chambre} · ${nomCourt(a.patientId)}`;
  $('revoir-titre').textContent = `${a.libelle} · ${libelleNiveau(a)} · ${valeurAffichee(a.valeurDeclenchement, a.type)} ${a.unite || ''}`;
  $('revoir-note').textContent = `Début ${fmtDateHeure.format(debutAlerte)} · mesures de 5 min avant à 5 min après`
    + (r.garde ? ' (gardées avec l’alerte)' : ' (encore dans le détail récent)');
  const parType = new Map();
  for (const m of r.mesures) {
    if (!parType.has(m.type)) parType.set(m.type, []);
    parType.get(m.type).push([instantMs(m.horodatage), m.valeur]);
  }
  const types = [...parType.keys()].sort((x, y) => infoType(x).ordre - infoType(y).ordre);
  const debut = debutAlerte - 5 * 60e3, fin = debutAlerte + 5 * 60e3;
  $('revoir-graphes').replaceChildren(...(types.length ? types.map((t) => {
    const pts = parType.get(t);
    const vals = pts.map((p) => p[1]);
    return blocGraphe(libelleType(t), `min ${valeurAffichee(Math.min(...vals), t)} · max ${valeurAffichee(Math.max(...vals), t)}`,
      graphe({ type: t, debut, fin, ligne: pts, seuil: seuilDe(a.patientId, t), repere: debutAlerte }));
  }) : [Object.assign(document.createElement('p'), { className: 'vide', textContent: 'Aucune mesure autour de cette alerte (appareil muet ou débranché).' })]));
  $('revoir').showModal();
}

export async function chargerDossiers() {
  $('bilan').hidden = true;
  $('dossiers-liste').hidden = false;
  const liste = (await lireJson('/api/sejours/termines?nombre=100')) || [];
  $('dossiers-corps').replaceChildren(...liste.map((s) => {
    const tr = document.createElement('tr');
    tr.tabIndex = 0;
    tr.dataset.service = s.unite || '';
    const sortie = instantMs(s.sortie), admission = instantMs(s.admission);
    for (const [texte, classe] of [[fmtDateHeure.format(sortie), 'heure'], [plusieursServices() ? `${s.chambre} ${serviceCourt(s.unite)}` : s.chambre, ''],
      [`${s.nom} ${s.prenom} · ${s.age} ans`, ''], [s.pathologieLibelle || s.motif, ''],
      [duree(sortie - admission), 'num'], [s.motifSortieLibelle || '—', s.motifSortie === 'DECES' ? 'issue-deces' : '']]) {
      const td = document.createElement('td');
      if (classe) td.className = classe;
      td.textContent = texte;
      tr.appendChild(td);
    }
    tr.addEventListener('click', () => ouvrirBilan(s.sejour));
    tr.addEventListener('keydown', (e) => { if (e.key === 'Enter') ouvrirBilan(s.sejour); });
    return tr;
  }));
  chercherSortis();
}

async function ouvrirBilan(id) {
  const r = await lireJson(`/api/sejours/bilan?sejour=${encodeURIComponent(id)}`);
  if (!r) return;
  const s = r.sejour;
  $('dossiers-liste').hidden = true;
  $('bilan').hidden = false;
  $('bilan-pdf').hidden = !peut('EXPORTER');
  $('bilan-pdf').href = urlBilanPdf(s.sejour);
  const admission = instantMs(s.admission), sortie = instantMs(s.sortie);
  $('bilan-titre').textContent = `${s.nom} ${s.prenom}`;
  $('bilan-sous-titre').textContent = `${s.age} ans · ${s.sexe === 'F' ? 'femme' : 'homme'} · chambre ${s.chambre} · `
    + `${fmtDateHeure.format(admission)} → ${fmtDateHeure.format(sortie)} (${duree(sortie - admission)}) · ${s.motifSortieLibelle}`;
  const dl = $('bilan-identite');
  dl.replaceChildren();
  for (const [k, v] of [['Motif', s.motif], ['Pathologie', s.pathologieLibelle], ['Médecin', s.medecin],
    ['Entrée', s.modeEntree], ['Allergies', s.allergies], ['Antécédents', s.antecedents], ['IPP', s.patientId]]) {
    const dt = document.createElement('dt'); dt.textContent = k;
    const dd = document.createElement('dd'); dd.textContent = v || '—';
    const div = document.createElement('div'); div.append(dt, dd); dl.append(div);
  }
  $('bilan-attente').hidden = r.parametres.length > 0;
  const params = r.parametres.slice().sort((x, y) => infoType(x.type).ordre - infoType(y.type).ordre);
  $('bilan-graphes').replaceChildren(...params.map((p) => {
    const t0 = instantMs(p.debut), pas = p.pasSecondes * 1000;
    const bande = p.points.map((v, i) => [t0 + i * pas + pas / 2, v && v[0], v && v[1]]);
    const ligne = p.points.map((v, i) => [t0 + i * pas + pas / 2, v && v[2]]);
    const seuil = s.seuils && s.seuils[p.type];
    const pasTexte = pas >= 3600e3 ? `${pas / 3600e3} h` : `${pas / 60e3} min`;
    return blocGraphe(libelleType(p.type),
      `moy. ${valeurAffichee(p.moyenne, p.type)} · min ${valeurAffichee(p.min, p.type)} · max ${valeurAffichee(p.max, p.type)} ${p.unite} · un point toutes les ${pasTexte}`,
      graphe({ type: p.type, debut: admission, fin: sortie, ligne, bande, seuil }));
  }));
  const ul = $('bilan-alertes');
  ul.replaceChildren(...(r.alertes.length ? r.alertes.map((a) => {
    const li = document.createElement('li');
    const t = document.createElement('span');
    t.textContent = `${fmtDateHeure.format(instantMs(a.debut))} · ${a.libelle} · ${libelleNiveau(a)} · ${valeurAffichee(a.valeurDeclenchement, a.type)} ${a.unite || ''}`
      + (a.fin ? ` · ${duree(instantMs(a.fin) - instantMs(a.debut))}` : '');
    const b = document.createElement('button');
    b.type = 'button'; b.className = 'bouton-lien'; b.textContent = 'Revoir';
    b.addEventListener('click', () => revoirAlerte(a.id));
    li.append(t, b);
    return li;
  }) : [Object.assign(document.createElement('li'), { textContent: 'Aucune alerte pendant le séjour.' })]));
}

export function chercherSortis() {
  const mots = $('recherche').value.trim().toLocaleLowerCase('fr-FR').split(/\s+/);
  const lignes = [...$('dossiers-corps').children];
  for (const tr of lignes) {
    const texte = tr.textContent.toLocaleLowerCase('fr-FR');
    tr.hidden = !dansService(tr.dataset.service) || !mots.every((m) => texte.includes(m));
  }
  $('dossiers-vide').hidden = lignes.some((tr) => !tr.hidden);
  $('dossiers-vide').textContent = lignes.length ? 'Aucun patient sorti ne correspond.' : 'Aucun patient sorti pour l\'instant.';
}
