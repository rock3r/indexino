package dev.sebastiano.indexino.topology.bazel;

import java.io.OutputStreamWriter;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** Invented direct client; never launches Bazel or any descendant. */
public final class BazelProcessFixture {
    public static void main(String[] args) throws Exception {
        if (args[0].equals("output")) {
            for (int i = 0; i < 12000; i++) {
                System.out.println("//invented:Source" + i + ".kt");
            }
            System.err.println("diagnostic");
            System.exit(7);
        }
        if (args[0].equals("closed-output")) {
            System.out.close();
            System.err.close();
        }
        String pid = Long.toString(ProcessHandle.current().pid());
        if (args.length >= 2) {
            Files.writeString(Path.of(args[1]), pid);
        }
        if (args.length >= 3) {
            int port = Integer.parseInt(args[2]);
            try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port);
                    OutputStreamWriter writer =
                            new OutputStreamWriter(
                                    socket.getOutputStream(), StandardCharsets.UTF_8)) {
                writer.write(pid);
                writer.write('\n');
                writer.flush();
            }
        }
        Thread.sleep(120000);
    }
}
