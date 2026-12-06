package tpf;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;

public final class Ficheiros {
    private Ficheiros() { }

    public static void escreverAtomico(Path destino, String texto) throws IOException {
        escreverAtomico(destino, texto.getBytes(StandardCharsets.UTF_8));
    }

    // Escreve num temporário da mesma pasta e só depois o move por cima do destino.
    public static void escreverAtomico(Path destino, byte[] dados) throws IOException {
        Path pasta = destino.toAbsolutePath().getParent();
        Files.createDirectories(pasta);
        Path temp = pasta.resolve(destino.getFileName() + ".tmp");
        try (FileChannel file = FileChannel.open(temp, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING)) {
            ByteBuffer buffer = ByteBuffer.wrap(dados);
            while (buffer.hasRemaining()) file.write(buffer);
            file.force(true);
        }
        Files.move(temp, destino, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }
}
