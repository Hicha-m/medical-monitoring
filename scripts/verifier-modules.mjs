// Vérifie le JavaScript du tableau de bord sans l'exécuter : syntaxe de chaque module, et chaque nom importé existe.
// Une faute de frappe dans un import empêche toute la page de démarrer, et « node --check » ne la voit pas.
// Usage : node --experimental-vm-modules --no-warnings scripts/verifier-modules.mjs
import { readFileSync, readdirSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import vm from 'node:vm';

const web = resolve(import.meta.dirname, '../src/main/resources/web');
const modules = new Map();
function charger(chemin) {
  if (!modules.has(chemin)) modules.set(chemin, new vm.SourceTextModule(readFileSync(chemin, 'utf8'), { identifier: chemin }));
  return modules.get(chemin);
}
await charger(join(web, 'app.js')).link((nom, parent) => charger(resolve(dirname(parent.identifier), nom)));

// Un fichier jamais importé est mort ; un fichier non préchargé par index.html ralentit l'ouverture de la page.
const page = readFileSync(join(web, 'index.html'), 'utf8');
const oublis = readdirSync(join(web, 'tableau')).flatMap((f) => [
  modules.has(join(web, 'tableau', f)) ? null : `tableau/${f} n'est importé par aucun module`,
  page.includes(`<link rel="modulepreload" href="tableau/${f}">`) ? null : `tableau/${f} n'est pas préchargé dans index.html`,
]).filter(Boolean);
if (oublis.length) { console.error(oublis.join('\n')); process.exit(1); }
console.log(`${modules.size} modules vérifiés`);
