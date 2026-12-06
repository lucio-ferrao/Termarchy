package com.termux.terminal;

/**
 * Takes out of the output the size of the session on the other end, which a {@code zmx attach} started with
 * {@code ZMX_REPORT_SIZE} writes as {@code ESC ] 7739 ; <cols> ; <rows> BEL} when this terminal does not lead the
 * session: the program there writes for that size, not for this terminal's. A sequence split between reads is held
 * until the rest arrives. Anything that only looks like the start of one goes on as output.
 */
public final class RemoteSizeScanner {

    /** Receives the output in order, with the sizes where they were in it. */
    public interface Sink {
        void output(byte[] data, int offset, int length);

        void size(int columns, int rows);
    }

    private static final byte ESC = 0x1b;
    private static final byte BEL = 0x07;
    private static final byte[] PREFIX = {ESC, ']', '7', '7', '3', '9', ';'};
    /** The prefix, two numbers of up to five digits, the separator and BEL. */
    private static final int MAX_LENGTH = PREFIX.length + 12;
    private static final int MAX_DIMENSION = 10_000;

    private final byte[] mHeld = new byte[MAX_LENGTH];
    private int mHeldLength;

    public void feed(byte[] data, int offset, int length, Sink sink) {
        int end = offset + length;
        int plainStart = offset;
        int i = offset;
        while (i < end) {
            byte b = data[i];
            if (mHeldLength == 0) {
                if (b == ESC) {
                    if (i > plainStart) sink.output(data, plainStart, i - plainStart);
                    mHeld[mHeldLength++] = b;
                    plainStart = i + 1;
                }
                i++;
                continue;
            }
            if (mHeldLength < PREFIX.length) {
                if (b == PREFIX[mHeldLength]) {
                    mHeld[mHeldLength++] = b;
                    plainStart = ++i;
                } else {
                    // Not ours: the held bytes were output, and this byte is looked at afresh.
                    release(sink);
                    plainStart = i;
                }
                continue;
            }
            if (b == BEL) {
                finish(sink);
                plainStart = ++i;
            } else if (((b >= '0' && b <= '9') || b == ';') && mHeldLength < MAX_LENGTH - 1) {
                mHeld[mHeldLength++] = b;
                plainStart = ++i;
            } else {
                release(sink);
                plainStart = i;
            }
        }
        if (i > plainStart) sink.output(data, plainStart, i - plainStart);
    }

    private void release(Sink sink) {
        sink.output(mHeld.clone(), 0, mHeldLength);
        mHeldLength = 0;
    }

    private void finish(Sink sink) {
        String params = new String(mHeld, PREFIX.length, mHeldLength - PREFIX.length, java.nio.charset.StandardCharsets.US_ASCII);
        String[] parts = params.split(";", -1);
        int columns = parts.length == 2 ? parse(parts[0]) : -1;
        int rows = parts.length == 2 ? parse(parts[1]) : -1;
        if (columns > 0 && rows > 0) {
            mHeldLength = 0;
            sink.size(columns, rows);
        } else {
            mHeld[mHeldLength++] = BEL;
            release(sink);
        }
    }

    private static int parse(String digits) {
        if (digits.isEmpty() || digits.length() > 5) return -1;
        int value = Integer.parseInt(digits);
        return value < MAX_DIMENSION ? value : -1;
    }
}
