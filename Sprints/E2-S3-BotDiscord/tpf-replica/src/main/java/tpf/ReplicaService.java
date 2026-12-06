package tpf;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.Signature;
import java.util.List;
import java.util.concurrent.*;
import java.util.stream.Stream;

/** Uso: ReplicaService <id> <url> <quotaBytes> [token] */
public final class ReplicaService {

    private static final String MARCA_REGISTADA = "registada";

    private final String id;
    private final URI url;
    private final long quota;
    private final String token;
    private final Path pasta;
    private final KeyPair chaves;
    private final Eventos eventos;
    private final String falhaAck = System.getProperty("tpf.falhaAck", "");
    private final ScheduledExecutorService temporizador = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "replica-temporizador");
        thread.setDaemon(true);
        return thread;
    });

    private volatile boolean registada;
    private volatile boolean autenticada;
    private volatile Ligacao ligacao;
    private long usados;

    // Prepara a pasta dados-<id>/, as chaves e o espaço já ocupado.
    private ReplicaService(String id, URI url, long quota, String token) throws IOException, GeneralSecurityException {
        this.id = id;
        this.url = url;
        this.quota = quota;
        this.token = token;
        this.pasta = Path.of("dados-" + id);
        Files.createDirectories(pasta);
        this.eventos = new Eventos(Path.of("eventos-" + id + ".txt"));
        this.chaves = Chaves.lerOuCriar(pasta).par();
        this.registada = Files.exists(pasta.resolve(MARCA_REGISTADA));
        this.usados = somarBins();
    }

    public static void main(String[] args) {
        if (args.length < 3 || args.length > 4) {
            System.err.println("Uso: ReplicaService <id> <url> <quotaBytes> [token]");
            System.exit(2);
        }
        String id = args[0];
        if (!id.matches("[A-Za-z0-9_-]{1,32}")) {
            System.err.println("id inválido: usa letras, dígitos, '-' ou '_'.");
            System.exit(2);
        }
        URI url;
        long quota;
        try {
            url = URI.create(args[1]);
            if (!"ws".equals(url.getScheme()) && !"wss".equals(url.getScheme())) throw new IllegalArgumentException();
        } catch (IllegalArgumentException exception) {
            System.err.println("url inválido (ex.: ws://localhost:8765).");
            System.exit(2);
            return;
        }
        try {
            quota = Long.parseLong(args[2]);
            if (quota < 0) throw new NumberFormatException();
        } catch (NumberFormatException exception) {
            System.err.println("quotaBytes deve ser um inteiro >= 0.");
            System.exit(2);
            return;
        }
        String token = args.length == 4 ? args[3] : null;

        try {
            ReplicaService replica = new ReplicaService(id, url, quota, token);
            if (!replica.registada && token == null) {
                System.err.println("Primeiro arranque desta réplica: falta o token gerado com /replica-token.");
                System.exit(2);
            }
            System.out.println("Réplica " + id + ": " + replica.usados + "/" + quota + " bytes usados, "
                    + replica.inventario().size() + " chunks.");
            replica.arrancar();
        } catch (IOException | GeneralSecurityException exception) {
            System.err.println("Não foi possível arrancar a réplica: " + exception.getMessage());
            System.exit(1);
        }
    }

    // Liga, espera que a ligação caia e volta a tentar com backoff exponencial (1 s, 2 s, ... 30 s).
    private void arrancar() {
        temporizador.scheduleAtFixedRate(this::heartbeat, Wire.PERIODO_HB_MS, Wire.PERIODO_HB_MS, TimeUnit.MILLISECONDS);
        long backoff = Wire.BACKOFF_MIN_MS;
        while (true) {
            CountDownLatch fechada = new CountDownLatch(1);
            try {
                ligacao = Ligacao.abrir(url, this::aoReceber, motivo -> aoFechar(motivo, fechada));
                backoff = Wire.BACKOFF_MIN_MS;
                enviarOla();
                fechada.await();
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException exception) {
                eventos.registar("ERRO", "ligação falhou: " + causa(exception));
            }
            eventos.registar("RELIGAR", Long.toString(backoff));
            try {
                Thread.sleep(backoff);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                return;
            }
            backoff = Math.min(backoff * 2, Wire.BACKOFF_MAX_MS);
        }
    }

    // No 1.º registo envia a chave pública e o token; depois só o id.
    private void enviarOla() {
        Mensagens.Ola ola = registada
                ? new Mensagens.Ola(id, null, null)
                : new Mensagens.Ola(id, Chaves.publicaB64(chaves), token);
        ligacao.enviar(ola.formatar());
    }

    private void aoReceber(String mensagem) {
        try {
            switch (Mensagens.tipo(mensagem)) {
                case Mensagens.DESAFIO -> responderDesafio(Mensagens.nonceDoDesafio(mensagem));
                case Mensagens.STORE -> guardar(Mensagens.Store.parse(mensagem));
                default -> eventos.registar("ERRO", "mensagem inesperada: " + Mensagens.resumo(mensagem));
            }
        } catch (IllegalArgumentException | IOException | GeneralSecurityException exception) {
            eventos.registar("ERRO", exception.getMessage());
        }
    }

    // Assina "tpf-registo|" + id + "|" + nonceB64, subscreve os seus tópicos e envia o inventário.
    private void responderDesafio(String nonceB64) throws IOException, GeneralSecurityException {
        Signature assinatura = Signature.getInstance("Ed25519");
        assinatura.initSign(chaves.getPrivate());
        assinatura.update(Mensagens.textoAssinado(id, nonceB64).getBytes(StandardCharsets.UTF_8));
        Ligacao atual = ligacao;
        atual.enviar(new Mensagens.Prova(id, Mensagens.b64(assinatura.sign())).formatar());
        atual.enviar(Mensagens.sub(Wire.topicoReplica(id)));
        atual.enviar(Mensagens.sub(Wire.TOPICO_CTL));
        atual.enviar(pub(new Mensagens.Inventario(id, inventario()).formatar()));
        autenticada = true;
        eventos.registar("LIGADO", url.toString());
        heartbeat();
        // O hub fecha logo a ligação se a PROVA ou o token forem recusados; se continuar aberta, ficou registada.
        if (!registada) temporizador.schedule(() -> confirmarRegisto(atual), 1, TimeUnit.SECONDS);
    }

    private void confirmarRegisto(Ligacao atual) {
        if (!atual.aberta() || registada) return;
        try {
            Ficheiros.escreverAtomico(pasta.resolve(MARCA_REGISTADA), id + "\n");
            registada = true;
        } catch (IOException exception) {
            eventos.registar("ERRO", "não foi possível gravar a marca de registo: " + exception.getMessage());
        }
    }

    private void heartbeat() {
        Ligacao atual = ligacao;
        if (!autenticada || atual == null || !atual.aberta()) return;
        long ocupados;
        synchronized (this) { ocupados = usados; }
        atual.enviar(pub(new Mensagens.Heartbeat(id, ocupados, quota).formatar()));
    }

    // STORE: quota, hash, gravação atómica e só depois ACK.
    private synchronized void guardar(Mensagens.Store store) throws IOException {
        String chunkId = store.chunkId();
        if (!chunkId.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("chunkId inválido no STORE");
        if (Files.exists(bin(chunkId))) {
            enviarAck(chunkId, Mensagens.sha256Hex(Files.readAllBytes(bin(chunkId))));
            return;
        }
        byte[] binario = Mensagens.deB64(store.binB64());
        byte[] cabecalho = Mensagens.deB64(store.hdrB64());
        if (usados + binario.length > quota) {
            eventos.registar("QUOTA", chunkId + " " + binario.length + " bytes; usados " + usados + "/" + quota);
            return;
        }
        String sha = Mensagens.sha256Hex(binario);
        if (!sha.equals(chunkId)) {
            eventos.registar("ERRO", "STORE recusado: SHA-256 diferente do chunkId " + chunkId);
            return;
        }
        Ficheiros.escreverAtomico(hdr(chunkId), cabecalho);
        Ficheiros.escreverAtomico(bin(chunkId), binario);
        usados += binario.length;
        eventos.registar("STORE", chunkId + " " + binario.length + " bytes");
        enviarAck(chunkId, sha);
    }

    // -Dtpf.falhaAck=hash ou -Dtpf.falhaAck=id:<outra> introduzem falhas de propósito (experiências 8 e 9).
    private void enviarAck(String chunkId, String sha) {
        String idNoAck = id;
        if ("hash".equals(falhaAck)) sha = "0".repeat(64);
        if (falhaAck.startsWith("id:")) idNoAck = falhaAck.substring(3);
        ligacao.enviar(pub(new Mensagens.Ack(idNoAck, chunkId, sha).formatar()));
    }

    private void aoFechar(String motivo, CountDownLatch fechada) {
        autenticada = false;
        eventos.registar("DESLIGADO", motivo);
        fechada.countDown();
    }

    private static String pub(String mensagem) {
        return new Mensagens.Pub(Wire.TOPICO_LIDER, mensagem).formatar();
    }

    private static String causa(Throwable erro) {
        while (erro.getCause() != null) erro = erro.getCause();
        return erro.getClass().getSimpleName() + (erro.getMessage() == null ? "" : ": " + erro.getMessage());
    }

    // Espaço ocupado: soma dos .bin já guardados.
    private long somarBins() throws IOException {
        long total = 0;
        try (Stream<Path> ficheiros = Files.list(pasta)) {
            for (Path p : ficheiros.filter(x -> x.getFileName().toString().endsWith(".bin")).toList()) {
                total += Files.size(p);
            }
        }
        return total;
    }

    // Os chunkIds são os nomes dos .bin sem a extensão.
    private List<String> inventario() throws IOException {
        try (Stream<Path> ficheiros = Files.list(pasta)) {
            return ficheiros.map(p -> p.getFileName().toString())
                    .filter(nome -> nome.endsWith(".bin"))
                    .map(nome -> nome.substring(0, nome.length() - 4))
                    .sorted()
                    .toList();
        }
    }

    private Path bin(String chunkId) { return pasta.resolve(chunkId + ".bin"); }
    private Path hdr(String chunkId) { return pasta.resolve(chunkId + ".hdr"); }
}
