package com.medmon.modele;

import java.time.Instant;

/** Prise en compte d'une alerte par un soignant : qui, et quand. Partagée par tous les écrans. */
public record Acquittement(long alerteId, String par, Instant a) {}
