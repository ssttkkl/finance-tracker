import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

class CashWriteSetUtf8Window {
    private static final int WINDOW_CHARS = 4096;
    private static final long SEED = 0xcbf29ce484222325L;
    private static final ThreadMXBean THREAD = (ThreadMXBean) ManagementFactory.getThreadMXBean();

    @FunctionalInterface
    interface Decode {
        long check(byte[] input) throws CharacterCodingException;
    }

    private static long consume(long examined, CharBuffer chars) {
        while (chars.hasRemaining()) {
            examined = (examined ^ chars.get()) * 0x100000001b3L;
        }
        return examined;
    }

    private static long whole(byte[] input) throws CharacterCodingException {
        var decoded = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(input));
        return consume(SEED, decoded);
    }

    private static long window(byte[] input, int start, int length) throws CharacterCodingException {
        var bytes = ByteBuffer.wrap(input, start, length);
        var decoder = StandardCharsets.UTF_8.newDecoder();
        var chars = CharBuffer.allocate(WINDOW_CHARS);
        long examined = SEED;
        while (true) {
            var result = decoder.decode(bytes, chars, true);
            if (result.isError()) result.throwException();
            chars.flip();
            examined = consume(examined, chars);
            chars.clear();
            if (result.isUnderflow()) break;
        }
        var flush = decoder.flush(chars);
        if (flush.isError()) flush.throwException();
        if (!flush.isUnderflow()) throw new AssertionError("UTF-8 decoder retained data");
        chars.flip();
        return consume(examined, chars);
    }

    private static long window(byte[] input) throws CharacterCodingException {
        return window(input, 0, input.length);
    }

    private static void expectInvalid(Decode read, byte[] input) {
        try {
            read.check(input);
            throw new AssertionError("Malformed UTF-8 was accepted");
        } catch (CharacterCodingException expected) {
            // The canonical JSON parser has not run at this point.
        }
    }

    private static long[] sample(Decode read, byte[] bytes, long expected) throws CharacterCodingException {
        long before = THREAD.getCurrentThreadAllocatedBytes();
        long start = System.nanoTime();
        long actual = read.check(bytes);
        long elapsed = System.nanoTime() - start;
        long allocated = THREAD.getCurrentThreadAllocatedBytes() - before;
        if (actual != expected) throw new AssertionError("Different decoded UTF-16 units");
        return new long[]{ allocated, elapsed };
    }

    public static void main(String[] args) throws CharacterCodingException {
        for (int offset = -3; offset <= 3; offset++) {
            var prefix = "x".repeat(WINDOW_CHARS + offset);
            var data = (prefix + "界😀" + "y".repeat(8)).getBytes(StandardCharsets.UTF_8);
            if (whole(data) != window(data)) throw new AssertionError("UTF-8 boundary mismatch");
            var target = "界😀".getBytes(StandardCharsets.UTF_8);
            if (whole(target) != window(data, prefix.length(), target.length)) throw new AssertionError("Source range mismatch");
            byte[] malformed = data.clone();
            malformed[prefix.length() + 1] = 0;
            expectInvalid(CashWriteSetUtf8Window::whole, malformed);
            expectInvalid(CashWriteSetUtf8Window::window, malformed);
            expectInvalid(value -> window(value, prefix.length() + 1, target.length - 1), data);
        }
        int[] rows = { 64, 1536, 3072 };
        String unit = "{\"source\":\"现金流水 😀 " + "test".repeat(46) + "\",\"number\":-0.0E+002},\n";
        for (int count : rows) {
            byte[] input = unit.repeat(count).getBytes(StandardCharsets.UTF_8);
            long expected = whole(input);
            for (int index = 0; index < 5; index++) {
                sample(CashWriteSetUtf8Window::whole, input, expected);
                sample(CashWriteSetUtf8Window::window, input, expected);
            }
            long[][] allocated = new long[2][6];
            long[][] elapsed = new long[2][6];
            Decode[] readers = {CashWriteSetUtf8Window::whole, CashWriteSetUtf8Window::window};
            for (int pair = 0; pair < 6; pair++) {
                for (int position = 0; position < 2; position++) {
                    int arm = (pair + position) % 2;
                    long[] sample = sample(readers[arm], input, expected);
                    allocated[arm][pair] = sample[0];
                    elapsed[arm][pair] = sample[1];
                }
            }
            for (int arm = 0; arm < 2; arm++) {
                Arrays.sort(allocated[arm]);
                Arrays.sort(elapsed[arm]);
                System.out.printf("%d\t%s\t%d\t%d%n", input.length, arm == 0 ? "whole" : "window",
                    (allocated[arm][2] + allocated[arm][3]) / 2, (elapsed[arm][2] + elapsed[arm][3]) / 2);
            }
        }
    }
}
