package com.medmon.persistance;

import com.medmon.modele.Revocation;

import java.util.List;

/** Certificats d'appareils révoqués (ADR 0020), gardés en base pour survivre à un redémarrage et à une restauration. */
public interface RevocationRepository {
    List<Revocation> toutes();

    /** Ajoute la révocation ; sans effet si elle existe déjà (la première fait foi). */
    void ajouter(Revocation r);

    /** @return false si cette révocation n'existait pas */
    boolean retirer(String appareilId, String serie);
}
