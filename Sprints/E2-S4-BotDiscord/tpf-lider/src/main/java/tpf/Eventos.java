package tpf;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;

/** Uma linha por evento (instante;NOME;detalhes); pode ser usado por várias threads. */
public final class Eventos {
    private final Path ficheiro;

    // Escolhe o ficheiro em que esta instância vai guardar o histórico de eventos.
    public Eventos(Path ficheiro) {
        this.ficheiro = ficheiro;
    }

    // Acrescenta ao log uma linha com instante, nome e detalhe do evento e mostra-a na consola.
    public synchronized void registar(String nome, String detalhes) {
        String linha = System.currentTimeMillis() + ";" + nome + ";" + detalhes + "\n";
        try {
            Path pasta = ficheiro.toAbsolutePath().getParent();
            if (pasta != null) Files.createDirectories(pasta);
            Files.writeString(ficheiro, linha, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException exception) {
            System.err.println("Falha a registar o evento " + nome + ": " + exception.getMessage());
        }
        System.out.println("[" + nome + "] " + detalhes);
    }
}
