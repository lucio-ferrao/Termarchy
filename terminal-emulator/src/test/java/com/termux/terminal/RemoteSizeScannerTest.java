package com.termux.terminal;

import static org.junit.Assert.assertEquals;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

public class RemoteSizeScannerTest {

    /** What the scanner passed on: output as text, a size as {@code <cols>x<rows>}, in order. */
    private static final class Recorder implements RemoteSizeScanner.Sink {
        final List<String> events = new ArrayList<>();
        private final ByteArrayOutputStream mOutput = new ByteArrayOutputStream();

        @Override
        public void output(byte[] data, int offset, int length) {
            mOutput.write(data, offset, length);
        }

        @Override
        public void size(int columns, int rows) {
            flush();
            events.add(columns + "x" + rows);
        }

        List<String> done() {
            flush();
            return events;
        }

        private void flush() {
            if (mOutput.size() > 0) events.add(mOutput.toString(StandardCharsets.ISO_8859_1));
            mOutput.reset();
        }
    }

    private static List<String> scan(String... chunks) {
        RemoteSizeScanner scanner = new RemoteSizeScanner();
        Recorder recorder = new Recorder();
        for (String chunk : chunks) {
            byte[] bytes = chunk.getBytes(StandardCharsets.ISO_8859_1);
            scanner.feed(bytes, 0, bytes.length, recorder);
        }
        return recorder.done();
    }

    @Test
    public void takesTheSizeOutOfTheOutput() {
        assertEquals(List.of("before", "95x56", "after"), scan("before\u001b]7739;95;56\u0007after"));
    }

    @Test
    public void aSequenceSplitAnywhereIsHeldUntilItsEnd() {
        String whole = "ab\u001b[1m\u001b]7739;120;40\u0007cd";
        for (int cut = 0; cut <= whole.length(); cut++) {
            assertEquals("cut at " + cut, List.of("ab\u001b[1m", "120x40", "cd"),
                scan(whole.substring(0, cut), whole.substring(cut)));
        }
    }

    @Test
    public void otherSequencesGoOnAsOutput() {
        String other = "\u001b]7501;state=idle\u0007\u001b]0;title\u0007\u001b[2J\u001b]77;x\u0007";
        assertEquals(List.of(other), scan(other));
    }

    @Test
    public void aMalformedSizeGoesOnAsOutput() {
        String malformed = "\u001b]7739;95\u0007\u001b]7739;0;5\u0007\u001b]7739;1;2;3\u0007\u001b]7739;123456;1\u0007";
        assertEquals(List.of(malformed), scan(malformed));
    }

    @Test
    public void anEscapeInsideTheSequenceStartsAfresh() {
        assertEquals(List.of("\u001b]77", "80x24"), scan("\u001b]77\u001b]7739;80;24\u0007"));
    }

    @Test
    public void heldBytesWaitForTheNextRead() {
        assertEquals(List.of("x"), scan("x\u001b]7739;80"));
    }
}
