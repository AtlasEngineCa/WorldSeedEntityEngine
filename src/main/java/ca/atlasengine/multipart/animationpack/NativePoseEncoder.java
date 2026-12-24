package ca.atlasengine.multipart.animationpack;

import static ca.atlasengine.multipart.animationpack.RuntimePoseWindow.fixed;
import static ca.atlasengine.multipart.animationpack.RuntimePoseWindow.fixedIdentity;

import ca.atlasengine.multipart.mql.ShaderExpression;

import java.util.*;

/**
 * Serializes local bone motion as base-128 palette digits. Every format starts with a directory
 * that leads each bone to its payload; bones with the same payload share it, and a bone at rest
 * has none. A payload never refers to another curve or packet.
 */
final class NativePoseEncoder {
    /** Where the slot header ends: see {@link NativePoseStream} for its fields. */
    static final int HEADER_BYTES = 36;
    /** Follows the motion in every slot: two root frames and the carrier's Z origin. */
    static final int ROOT_BYTES = 48, TRAILER_BYTES = ROOT_BYTES + 7;
    /** Directory formats. A bounded slot adds 2 and a dense one 1. */
    private static final int RANGES = 15, POINTS = 19, DIRECT = 23, EXPRESSIONS = 27, PIECEWISE = 31, PIECEWISE_TABLE = 35;

    private NativePoseEncoder() {}

    /** Encoded motion in {@code bytes} from {@link #HEADER_BYTES} to {@code end}; do not modify it. */
    record Motion(byte[] palette, byte[] bytes, int end, int format) {}

    /** The digits of one curve, in the smallest format that can hold it. */
    static Motion encode(
            double[][][] samples,
            ShaderExpression[][] expressions,
            int[][] expressionIds,
            NativePiecewiseChannel[][] piecewise,
            byte[] palette) {
        if (piecewise != null) return piecewise(piecewise, palette);
        if (expressions != null) return expressions(samples, expressions, expressionIds, palette);
        return samples(samples, palette);
    }

    /** Four samples of one channel, or null when it rests throughout. */
    private static int[] channel(double[][][] samples, int bone, int channel) {
        int[] values = new int[4];
        boolean rest = true;
        for (int sample = 0; sample < 4; sample++) {
            values[sample] = fixed(samples[sample][bone][channel]);
            rest &= values[sample] == fixedIdentity(channel);
        }
        return rest ? null : values;
    }

    private static Motion samples(double[][][] samples, byte[] palette) {
        record Range(int first, int last, List<Byte> payload) {}
        int bones = samples[0].length;
        var payloads = new ArrayList<List<Byte>>(bones);
        var ids = new LinkedHashMap<List<Byte>, Integer>();
        var ranges = new ArrayList<Range>();
        int moving = 0;
        for (int bone = 0; bone < bones; bone++) {
            int[][] channels = new int[9][];
            for (int c = 0; c < 9; c++) channels[c] = channel(samples, bone, c);
            var data = new ArrayList<Byte>();
            int modes = PackedNativeSamples.packBone(channels, data, palette);
            if (data.isEmpty()) {
                payloads.add(null);
                continue;
            }
            var payload = new ArrayList<Byte>();
            PackedNativeSamples.appendDigits(payload, modes, 4, palette);
            payload.addAll(data);
            payloads.add(payload);
            ids.putIfAbsent(payload, ids.size());
            moving++;
            int first = bone;
            if (!ranges.isEmpty() && ranges.getLast().last() == bone - 1 && ranges.getLast().payload().equals(payload))
                first = ranges.removeLast().first();
            ranges.add(new Range(first, bone, payload));
        }
        int pointBytes = moving * 3 + ids.size() * 2, rangeBytes = ranges.size() * 6;
        boolean points = ids.size() <= 128 && pointBytes < rangeBytes;
        int directory = points ? pointBytes : rangeBytes;
        if (bones * 2 < directory) return direct(DIRECT, payloads, List.of(), palette);

        int cursor = HEADER_BYTES + 2 + directory;
        int length = cursor;
        for (var payload : ids.keySet()) length += payload.size();
        byte[] bytes = slot(length);
        PackedNativeSamples.writeDigits(bytes, HEADER_BYTES, 2, points ? moving : ranges.size(), palette);
        var offsets = new HashMap<List<Byte>, Integer>();
        for (var payload : ids.keySet()) {
            offsets.put(payload, cursor);
            for (byte digit : payload) bytes[cursor++] = digit;
        }
        int at = HEADER_BYTES + 2;
        if (points) {
            for (int bone = 0; bone < bones; bone++) {
                if (payloads.get(bone) == null) continue;
                PackedNativeSamples.writeDigits(bytes, at, 2, bone, palette);
                bytes[at + 2] = palette[ids.get(payloads.get(bone))];
                at += 3;
            }
            for (var payload : ids.keySet()) {
                PackedNativeSamples.writeDigits(bytes, at, 2, offsets.get(payload), palette);
                at += 2;
            }
        } else for (var range : ranges) {
            PackedNativeSamples.writeDigits(bytes, at, 2, range.first(), palette);
            PackedNativeSamples.writeDigits(bytes, at + 2, 2, range.last(), palette);
            PackedNativeSamples.writeDigits(bytes, at + 4, 2, offsets.get(range.payload()), palette);
            at += 6;
        }
        return new Motion(palette.clone(), bytes, cursor, points ? POINTS : RANGES);
    }

    /**
     * Payloads are packed sample modes, a mask of the channels that are programs, the samples and
     * the programs: id14, bias21, gain21, phase biased by 32768, rate+1. Both clocks use native
     * committed progress; nothing runs on the client's own time.
     */
    private static Motion expressions(double[][][] samples, ShaderExpression[][] expressions, int[][] ids, byte[] palette) {
        var payloads = new ArrayList<List<Byte>>();
        for (int bone = 0; bone < expressions.length; bone++) {
            int mask = 0;
            int[][] channels = new int[9][];
            for (int c = 0; c < 9; c++) {
                if (expressions[bone][c] != null) mask |= 1 << c;
                else channels[c] = channel(samples, bone, c);
            }
            var data = new ArrayList<Byte>();
            int modes = PackedNativeSamples.packBone(channels, data, palette);
            for (int c = 0; c < 9; c++) {
                var program = expressions[bone][c];
                if (program == null) continue;
                PackedNativeSamples.appendDigits(data, ids[bone][c], 2, palette);
                PackedNativeSamples.appendDigits(data, fixed(program.bias()), 3, palette);
                PackedNativeSamples.appendDigits(data, fixed(program.gain()), 3, palette);
                PackedNativeSamples.appendDigits(data, program.phase() + 32768, 3, palette);
                PackedNativeSamples.appendDigits(data, program.rate() + 1, 1, palette);
            }
            payloads.add(data.isEmpty() ? null : masked(modes, mask, data, palette));
        }
        return direct(EXPRESSIONS, payloads, List.of(), palette);
    }

    private static List<Byte> masked(int modes, int mask, List<Byte> data, byte[] palette) {
        var payload = new ArrayList<Byte>(data.size() + 6);
        PackedNativeSamples.appendDigits(payload, modes, 4, palette);
        PackedNativeSamples.appendDigits(payload, mask, 2, palette);
        payload.addAll(data);
        return payload;
    }

    /**
     * Payloads are packed sample modes, a mask of the channels with knots, the samples and the
     * knots. With a header table they name their modes by a number in a table of all different
     * ones, and leave out an empty mask.
     */
    private static Motion piecewise(NativePiecewiseChannel[][] channels, byte[] palette) {
        record Curve(int modes, int mask, List<Byte> data) {}
        var curves = new ArrayList<Curve>();
        var headers = new LinkedHashMap<Integer, Integer>();
        for (var bone : channels) {
            int mask = 0;
            int[][] packed = new int[9][];
            for (int c = 0; c < 9; c++) {
                if (bone[c].identity(c)) continue;
                packed[c] = bone[c].packedValues();
                if (packed[c] == null) mask |= 1 << c;
            }
            var data = new ArrayList<Byte>();
            int modes = PackedNativeSamples.packBone(packed, data, palette);
            for (int c = 0; c < 9; c++) if ((mask & (1 << c)) != 0) bone[c].encode(data, palette);
            curves.add(data.isEmpty() ? null : new Curve(modes, mask, data));
            if (!data.isEmpty()) headers.putIfAbsent(modes, headers.size());
        }
        var table = headerTable(headers.keySet(), palette);
        int saved = -table.size();
        for (var curve : new HashSet<>(curves)) if (curve != null) saved += curve.mask() == 0 ? 5 : 3;
        boolean useTable = headers.size() <= 64 && saved > 0;
        var payloads = new ArrayList<List<Byte>>();
        for (var curve : curves) {
            if (curve == null) payloads.add(null);
            else if (!useTable) payloads.add(masked(curve.modes(), curve.mask(), curve.data(), palette));
            else {
                var payload = new ArrayList<Byte>();
                payload.add(palette[headers.get(curve.modes()) | (curve.mask() != 0 ? 64 : 0)]);
                if (curve.mask() != 0) PackedNativeSamples.appendDigits(payload, curve.mask(), 2, palette);
                payload.addAll(curve.data());
                payloads.add(payload);
            }
        }
        return useTable ? direct(PIECEWISE_TABLE, payloads, table, palette) : direct(PIECEWISE, payloads, List.of(), palette);
    }

    /**
     * All different sample modes, four digits each. Their highest digits hardly differ, so when it
     * is shorter those are stored once, and each mode has its number among them in 1 to 3 bits.
     */
    private static List<Byte> headerTable(Set<Integer> headers, byte[] palette) {
        var highDigits = new LinkedHashMap<Integer, Integer>();
        for (int modes : headers) highDigits.putIfAbsent(modes >>> 21, highDigits.size());
        int bits = highDigits.size() <= 2 ? 1 : highDigits.size() <= 4 ? 2 : 3;
        int perDigit = 7 / bits, packedHighs = highDigits.size() + (headers.size() + perDigit - 1) / perDigit;
        boolean packed = highDigits.size() <= 8 && packedHighs < headers.size();
        var table = new ArrayList<Byte>();
        table.add(palette[headers.size() & 127]);
        table.add(palette[packed ? highDigits.size() : 0]);
        if (packed) {
            for (int high : highDigits.keySet()) table.add(palette[high]);
            int digit = 0, count = 0;
            for (int modes : headers) {
                digit |= highDigits.get(modes >>> 21) << count++ * bits;
                if (count < perDigit) continue;
                table.add(palette[digit]);
                digit = count = 0;
            }
            if (count != 0) table.add(palette[digit]);
        }
        for (int modes : headers) PackedNativeSamples.appendDigits(table, modes, packed ? 3 : 4, palette);
        return table;
    }

    /** A directory with one offset per bone, 0 for a bone at rest. */
    private static Motion direct(int format, List<List<Byte>> payloads, List<Byte> table, byte[] palette) {
        int cursor = HEADER_BYTES + 2 + payloads.size() * 2 + table.size(), length = cursor;
        var offsets = new HashMap<List<Byte>, Integer>();
        offsets.put(null, 0);
        for (var payload : payloads)
            if (offsets.putIfAbsent(payload, length) == null) length += payload.size();
        byte[] bytes = slot(length);
        PackedNativeSamples.writeDigits(bytes, HEADER_BYTES, 2, payloads.size(), palette);
        for (int i = 0; i < table.size(); i++) bytes[cursor - table.size() + i] = table.get(i);
        for (int bone = 0; bone < payloads.size(); bone++) {
            int offset = offsets.get(payloads.get(bone));
            PackedNativeSamples.writeDigits(bytes, HEADER_BYTES + 2 + bone * 2, 2, offset, palette);
            for (int i = 0; offset != 0 && i < payloads.get(bone).size(); i++) bytes[offset + i] = payloads.get(bone).get(i);
        }
        return new Motion(palette.clone(), bytes, length, format);
    }

    private static byte[] slot(int length) {
        if (length + TRAILER_BYTES > RuntimePoseTransport.SLOT_BYTES)
            throw new UnsupportedOperationException("Bone motion needs " + (length + TRAILER_BYTES) + " bytes, more than a map slot holds");
        return new byte[RuntimePoseTransport.SLOT_BYTES];
    }
}
