package io.github.airajena.prahari.sim.traffic;

import io.github.airajena.prahari.core.Checkpoint;

/**
 * A request before it is sent, with accounts and devices as numbers.
 *
 * @param atMicros counted from the start of the run
 * @param device a device number, or {@link #USUAL} for the one this user has by then
 */
record Draft(long atMicros, Checkpoint checkpoint, int user, long device, int payee, long paise, Label label) {

    static final long USUAL = -1;

    static Draft payment(long at, int user, long device, int payee, long rupees, Label label) {
        return new Draft(at, Checkpoint.PAYMENT, user, device, payee, 100 * rupees, label);
    }

    static Draft addPayee(long at, int user, long device, int payee, Label label) {
        return new Draft(at, Checkpoint.ADD_PAYEE, user, device, payee, 0, label);
    }
}
