import ernest.ascrcpy.scrcpy.UdpReassembler;
import ernest.ascrcpy.scrcpy.VideoMeter;
import java.io.*;

// JVM bridge into the project's actual Kotlin implementation. Virtual clock, no decoder.
class Receiver {
    private final VideoMeter meter = new VideoMeter(true, 0);
    private final UdpReassembler receiver = new UdpReassembler(new byte[16], 0, meter);
    private int frames, resets;
    private long lastFrame, maxSilence;

    private void poll(long now) {
        maxSilence = Math.max(maxSilence, now - lastFrame);
        while (receiver.poll(now) != null) {
            frames++;
            lastFrame = now;
        }
        if (receiver.requestReset(now)) resets++;
    }

    public static void main(String[] args) throws IOException {
        var in = new DataInputStream(new BufferedInputStream(System.in));
        while (in.readBoolean()) {
            var run = new Receiver();
            long now = 0;
            int size;
            while ((size = in.readUnsignedShort()) != 0) {
                long arrival = in.readInt();
                if (size > 1152 || arrival < now || arrival > 3600000) throw new IOException("invalid trace");
                while (now + 20 < arrival) run.poll(now += 20);
                now = arrival;
                var bytes = new byte[size];
                in.readFully(bytes);
                run.receiver.accept(bytes, size, now, true);
                run.poll(now);
            }
            long end = Math.max(now, in.readInt());
            while (now < end) run.poll(now = Math.min(now + 20, end));
            System.out.printf("{\"deliveredFrames\":%d,\"maxSilenceMs\":%d,\"resetRequests\":%d," +
                "\"timeouts\":%d,\"syncLosses\":%d,\"fecRecoveredBlocks\":%d}%n",
                run.frames, run.maxSilence, run.resets, run.meter.getTimeouts().get(),
                run.meter.getSyncLosses().get(), run.meter.getFecBlocks().get());
        }
    }
}
