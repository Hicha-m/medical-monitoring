package com.medmon.persistance;

import com.medmon.modele.Mesure;
import com.medmon.modele.TypeParametre;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Écriture asynchrone et par paquets de l'historique des mesures (décision D-04 de docs/decisions.md).
 * <p>
 * {@link #enregistrer(Mesure)} ne touche pas la base : il dépose la mesure dans une file bornée et rend
 * la main tout de suite. Un thread écrivain unique vide la file par paquets de {@code tailleLot} au plus,
 * ou dès que {@code delaiMaxMs} s'est écoulé depuis la première mesure du paquet. Ainsi :
 * <ul>
 *   <li>une base lente ou en panne ne ralentit jamais la réception ni l'affichage temps réel ;</li>
 *   <li>une requête par paquet au lieu d'une par mesure (le coût d'un aller-retour est partagé).</li>
 * </ul>
 * <b>Base en panne</b> : le paquet en cours est réessayé (attente croissante, jusqu'à 5 s) et rien n'est perdu
 * tant que la file a de la place. File pleine : la mesure la plus ancienne est abandonnée et comptée
 * ({@link #abandonnees()}), car la plus récente compte davantage pour la surveillance.
 * Les alertes ne passent pas par ici : elles ont leur propre file (ADR 0033).
 */
public final class EcrivainParLots implements MesureRepository, AutoCloseable {
    private static final Logger LOG = Logger.getLogger(EcrivainParLots.class.getName());
    private static final long ATTENTE_MAX_REESSAI_MS = 5_000;

    private final MesureRepository cible;
    private final int tailleLot;
    private final long delaiMaxNanos;
    private final BlockingQueue<Mesure> file;
    private final Thread ecrivain;

    private final AtomicLong ecrites = new AtomicLong();
    private final AtomicLong abandonnees = new AtomicLong();
    private final AtomicLong echecs = new AtomicLong();
    private final AtomicLong lots = new AtomicLong();
    private volatile long dureeDernierLotNanos;
    private volatile boolean arret;

    public EcrivainParLots(MesureRepository cible, int tailleLot, long delaiMaxMs, int capaciteFile) {
        this.cible = Objects.requireNonNull(cible, "cible");
        if (tailleLot < 1 || delaiMaxMs < 1 || capaciteFile < tailleLot) {
            throw new IllegalArgumentException("paramètres de lot invalides");
        }
        this.tailleLot = tailleLot;
        this.delaiMaxNanos = TimeUnit.MILLISECONDS.toNanos(delaiMaxMs);
        this.file = new LinkedBlockingQueue<>(capaciteFile);
        this.ecrivain = Thread.ofPlatform().name("ecrivain-mesures").daemon(true).start(this::boucle);
    }

    @Override
    public void enregistrer(Mesure mesure) {
        Objects.requireNonNull(mesure, "mesure");
        if (arret) throw new PersistanceException("écrivain de mesures arrêté");
        while (!file.offer(mesure)) {
            // File pleine (base en panne depuis longtemps) : on sacrifie la plus ancienne.
            if (file.poll() != null && abandonnees.incrementAndGet() % 10_000 == 1) {
                LOG.severe("file d'écriture pleine : mesures les plus anciennes abandonnées (" + abandonnees.get() + ")");
            }
        }
    }

    @Override
    public void enregistrerLot(List<Mesure> mesures) {
        for (Mesure m : mesures) enregistrer(m);
    }

    /** Lit directement la base : les mesures encore dans la file (moins de delaiMaxMs) n'y sont pas encore. */
    @Override
    public List<Mesure> historique(String patientId, TypeParametre type, Instant depuis, Instant jusqua) {
        return cible.historique(patientId, type, depuis, jusqua);
    }

    private void boucle() {
        List<Mesure> lot = new ArrayList<>(tailleLot);
        long attenteReessaiMs = 100;
        while (!arret || !file.isEmpty() || !lot.isEmpty()) {
            try {
                if (lot.isEmpty()) remplir(lot);
                if (lot.isEmpty()) continue;
                long debut = System.nanoTime();
                cible.enregistrerLot(lot);
                dureeDernierLotNanos = System.nanoTime() - debut;
                ecrites.addAndGet(lot.size());
                lots.incrementAndGet();
                lot.clear();
                attenteReessaiMs = 100;
            } catch (InterruptedException e) {
                if (arret) break;
            } catch (RuntimeException e) {
                echecs.incrementAndGet();
                LOG.log(Level.WARNING, "écriture d'un lot de " + lot.size() + " mesures impossible, nouvel essai dans "
                        + attenteReessaiMs + " ms : " + e.getMessage());
                if (arret) break; // à l'arrêt, on n'insiste pas
                try {
                    Thread.sleep(attenteReessaiMs);
                } catch (InterruptedException ie) {
                    if (arret) break;
                }
                attenteReessaiMs = Math.min(ATTENTE_MAX_REESSAI_MS, attenteReessaiMs * 2);
            }
        }
    }

    /** Attend la première mesure, puis complète le lot jusqu'à tailleLot ou jusqu'au délai maximal. */
    private void remplir(List<Mesure> lot) throws InterruptedException {
        Mesure premiere = file.poll(100, TimeUnit.MILLISECONDS);
        if (premiere == null) return;
        lot.add(premiere);
        long limite = System.nanoTime() + delaiMaxNanos;
        while (lot.size() < tailleLot) {
            file.drainTo(lot, tailleLot - lot.size());
            if (lot.size() >= tailleLot) break;
            long reste = limite - System.nanoTime();
            if (reste <= 0 || arret) break;   // à l'arrêt, on écrit tout de suite ce qu'on a
            Mesure m = file.poll(Math.min(reste, TimeUnit.MILLISECONDS.toNanos(50)), TimeUnit.NANOSECONDS);
            if (m != null) lot.add(m);
        }
    }

    public int enAttente() { return file.size(); }

    public long ecrites() { return ecrites.get(); }

    public long abandonnees() { return abandonnees.get(); }

    public long echecs() { return echecs.get(); }

    public long lots() { return lots.get(); }

    public double dureeDernierLotMs() { return dureeDernierLotNanos / 1e6; }

    /** Écrit ce qui reste dans la file (au plus {@code attenteMs}), puis arrête l'écrivain. */
    public void close(long attenteMs) {
        arret = true;
        try {
            ecrivain.join(attenteMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (ecrivain.isAlive()) {
            ecrivain.interrupt();
            LOG.warning("arrêt : " + file.size() + " mesures non écrites");
        }
    }

    @Override
    public void close() { close(10_000); }
}
