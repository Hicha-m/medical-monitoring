package com.medmon.patients;

/** Reçoit les messages du SIH (admission, sortie, recensement) décodés par la réception. */
@FunctionalInterface
public interface ConsommateurAdmissions {
    void recevoir(CodecAdmission.Message message);
}
