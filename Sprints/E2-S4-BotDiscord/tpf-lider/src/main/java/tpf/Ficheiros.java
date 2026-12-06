package tpf;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;

public final class Ficheiros {
    // Impede instanciar o auxiliar de persistência.
    private Ficheiros() { }

    // Codifica texto em UTF-8 e usa o mesmo caminho que os ficheiros binários.
    public static void escreverAtomico(Path destino, String texto) throws IOException {
        escreverAtomico(destino, texto.getBytes(StandardCharsets.UTF_8));
    }

    // Força os bytes num temporário da mesma pasta e publica-os por substituição atómica.
    public static void escreverAtomico(Path destino, byte[] dados) throws IOException {
        Path pasta = destino.toAbsolutePath().getParent();
        Files.createDirectories(pasta);
        Path temp = Files.createTempFile(pasta, destino.getFileName() + ".", ".tmp");
        try {
            try (FileChannel ficheiro = FileChannel.open(temp, StandardOpenOption.WRITE)) {
                ByteBuffer buffer = ByteBuffer.wrap(dados);
                while (buffer.hasRemaining()) ficheiro.write(buffer);
                ficheiro.force(true);
            }
            mover(temp, destino);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    // Reexecuta a operação atómica perante conflitos transitórios de partilha do Windows.
    private static void mover(Path origem, Path destino) throws IOException {
        for (int tentativa = 0; ; tentativa++) {
            try {
                Files.move(origem, destino, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                return;
            } catch (AtomicMoveNotSupportedException exception) {
                throw exception;
            } catch (FileSystemException exception) {
                if (tentativa == 5 || !Files.exists(origem)) throw exception;
                try {
                    Thread.sleep(20L << tentativa);
                } catch (InterruptedException interrompida) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Escrita atómica interrompida", exception);
                }
            }
        }
    }
}
