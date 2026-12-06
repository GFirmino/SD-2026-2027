package tpf;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.MessageDigest;
import java.security.Signature;
import java.util.HexFormat;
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
    private final boolean falhaAckAntesDeGravar = Boolean.getBoolean("tpf.falha3");
    private final long silencioDeEnsaio = Long.getLong("tpf.ensaioSilencioHbMs", 0);
    private final long atrasoStoreDeEnsaio = Long.getLong("tpf.ensaioAtrasoStoreMs", 0);
    private volatile long ligadaDesde;
    private volatile Wire.Manifesto manifesto;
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
        Ficheiros.escreverAtomico(pasta.resolve("quota.txt"), Long.toString(quota) + "\n");
        this.chaves = Chaves.lerOuCriar(pasta).par();
        this.registada = Files.exists(pasta.resolve(MARCA_REGISTADA));
        this.usados = somarBins();
        this.manifesto = lerManifesto();
    }

    // DEFESA · Onde iniciam as réplicas?
    // Valida o ID, o endereço e a quota, exige o token no primeiro registo e arranca o serviço.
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

    // DEFESA · Onde se abre a ligação da réplica ao líder?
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

    // Encaminha DESAFIO para a autenticação e STORE para o armazenamento, registando mensagens inválidas.
    private void aoReceber(String mensagem) {
        try {
            switch (Mensagens.tipo(mensagem)) {
                case Mensagens.DESAFIO -> responderDesafio(Mensagens.nonceDoDesafio(mensagem));
                case Wire.REGISTO_OK -> autenticacaoAceite();
                case Mensagens.STORE -> guardar(Mensagens.Store.parse(mensagem));
                case Wire.FETCH -> buscar(Wire.Fetch.decode(mensagem));
                case Wire.DELETE -> apagar(Wire.Delete.decode(mensagem).chunkId());
                case Wire.MANIFESTO -> guardarManifesto(Wire.Manifesto.decode(mensagem));
                case Wire.MANIFESTO_PEDIDO -> enviarManifesto(Wire.PedidoManifesto.decode(mensagem).pedido());
                case Wire.INVENTARIO_PEDIDO -> enviarInventario(ligacao, Wire.PedidoInventario.decode(mensagem).pedido());
                case Wire.POSSE_PEDIDO -> provarPosse(Wire.PedidoPosse.decode(mensagem));
                case Wire.HB_PEDIDO -> {
                    String pedido = Wire.pedido(Mensagens.campos(mensagem, 2)[1]);
                    ligacao.enviar(pub(String.join(";", Wire.HB_RESPOSTA, id, pedido)));
                }
                default -> eventos.registar("ERRO", "mensagem inesperada: " + Mensagens.resumo(mensagem));
            }
        } catch (IllegalArgumentException | IOException | GeneralSecurityException exception) {
            eventos.registar("ERRO", exception.getMessage());
        }
    }

    // DEFESA · Onde assina a réplica o desafio?
    // Assina o prefixo do protocolo, o ID e o nonce recebido do líder.
    private void responderDesafio(String nonceB64) throws IOException, GeneralSecurityException {
        Signature assinatura = Signature.getInstance("Ed25519");
        assinatura.initSign(chaves.getPrivate());
        assinatura.update(Mensagens.textoAssinado(id, nonceB64).getBytes(StandardCharsets.UTF_8));
        ligacao.enviar(new Mensagens.Prova(id, Mensagens.b64(assinatura.sign())).formatar());
    }

    // Só inicia a atividade e grava a marca local depois da confirmação durável do hub.
    private void autenticacaoAceite() throws IOException {
        Ligacao atual = ligacao;
        if (!registada) confirmarRegisto(atual);
        atual.enviar(Mensagens.sub(Wire.topicoReplica(id)));
        atual.enviar(Mensagens.sub(Wire.TOPICO_CTL));
        enviarInventario(atual, "-");
        ligadaDesde = System.nanoTime();
        autenticada = true;
        eventos.registar("LIGADO", url.toString());
        heartbeat();
    }

    // Guarda a marca de registo quando a ligação usada no primeiro registo continua aberta.
    private void confirmarRegisto(Ligacao atual) {
        if (!atual.aberta() || registada) return;
        try {
            Ficheiros.escreverAtomico(pasta.resolve(MARCA_REGISTADA), id + "\n");
            registada = true;
        } catch (IOException exception) {
            eventos.registar("ERRO", "não foi possível gravar a marca de registo: " + exception.getMessage());
        }
    }

    // DEFESA · Onde é enviado o heartbeat?
    // Enquanto a ligação estiver autenticada e aberta, anuncia os bytes ocupados e a quota ao líder.
    private void heartbeat() {
        Ligacao atual = ligacao;
        if (!autenticada || atual == null || !atual.aberta()) return;
        if (silencioDeEnsaio > 0) {
            long ligadaMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - ligadaDesde);
            if (ligadaMs >= 2400 && ligadaMs < 2400 + silencioDeEnsaio) return;
        }
        long ocupados;
        synchronized (this) { ocupados = usados; }
        Wire.Manifesto guardado = manifesto;
        long versao = guardado == null ? 0 : guardado.versao();
        atual.enviar(pub(new Mensagens.Heartbeat(id, ocupados, quota, versao).formatar()));
    }

    // DEFESA · Onde grava a réplica o chunk?
    // STORE: quota, hash, gravação atómica e só depois ACK.
    private synchronized void guardar(Mensagens.Store store) throws IOException {
        String chunkId = store.chunkId();
        if (!chunkId.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("chunkId inválido no STORE");
        long anterior = Files.isRegularFile(bin(chunkId)) ? Files.size(bin(chunkId)) : 0;
        if (anterior > 0 && Files.isRegularFile(hdr(chunkId))
                && chunkId.equals(Mensagens.sha256Hex(Files.readAllBytes(bin(chunkId))))) {
            enviarAck(chunkId, chunkId);
            return;
        }
        byte[] binario = Mensagens.deB64(store.binB64());
        byte[] cabecalho = Mensagens.deB64(store.hdrB64());
        if (binario.length > quota - Math.max(0, usados - anterior)) {
            eventos.registar("QUOTA", chunkId + " " + binario.length + " bytes; usados " + usados + "/" + quota);
            return;
        }
        String sha = Mensagens.sha256Hex(binario);
        if (!sha.equals(chunkId)) {
            eventos.registar("ERRO", "STORE recusado: SHA-256 diferente do chunkId " + chunkId);
            return;
        }
        if (falhaAckAntesDeGravar) {
            eventos.registar("FALHA3", chunkId);
            ligacao.enviar(pub(new Mensagens.Ack(id, chunkId, sha).formatar())).join();
            Runtime.getRuntime().halt(73);
        }
        if (atrasoStoreDeEnsaio > 0) {
            try {
                Thread.sleep(atrasoStoreDeEnsaio);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IOException("STORE interrompido", exception);
            }
        }
        Ficheiros.escreverAtomico(hdr(chunkId), cabecalho);
        Ficheiros.escreverAtomico(bin(chunkId), binario);
        usados = Math.max(0, usados - anterior) + binario.length;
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

    // Marca a ligação como desligada e permite que o ciclo principal tente voltar a ligar.
    private void aoFechar(String motivo, CountDownLatch fechada) {
        autenticada = false;
        eventos.registar("DESLIGADO", motivo);
        fechada.countDown();
    }

    // Prepara uma publicação de heartbeat, inventário ou ACK no tópico do líder.
    private static String pub(String mensagem) {
        return new Mensagens.Pub(Wire.TOPICO_LIDER, mensagem).formatar();
    }

    // Encontra a exceção original e prepara a descrição usada no log de ligação.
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
                    .filter(nome -> nome.matches("[0-9a-f]{64}") && Files.isRegularFile(hdr(nome)))
                    .sorted()
                    .toList();
        }
    }


    // DEFESA · Onde responde a réplica a um FETCH?
    // Devolve os ficheiros tal como estão no disco. O líder verifica a cifra e os metadados.
    private synchronized void buscar(Wire.Fetch pedido) throws IOException {
        Path ficheiro = bin(pedido.chunkId());
        Path cabecalho = hdr(pedido.chunkId());
        if (!Files.isRegularFile(ficheiro) || !Files.isRegularFile(cabecalho)) return;

        String[] campos = Files.readString(cabecalho).strip().split(";", -1);
        int versao = 0;
        if (campos.length == 3) {
            try {
                versao = Integer.parseInt(campos[0]);
            } catch (NumberFormatException ignored) {
                // A versão inválida é devolvida como zero para o líder a rejeitar.
            }
        }
        Wire.Bloco bloco = new Wire.Bloco(pedido.chunkId(), versao,
                campos.length == 3 ? campos[1] : "", campos.length == 3 ? campos[2] : "",
                Mensagens.b64(Files.readAllBytes(ficheiro)));
        ligacao.enviar(pub(new Wire.Data(id, pedido.pedido(), bloco).encode()));
    }

    // Apaga primeiro o binário e volta a medir a ocupação que o heartbeat vai anunciar.
    private synchronized void apagar(String chunkId) throws IOException {
        boolean removido = Files.deleteIfExists(bin(chunkId));
        removido |= Files.deleteIfExists(hdr(chunkId));
        usados = somarBins();
        if (removido) eventos.registar("REMOVIDO", chunkId);
    }

    // Lê o envelope guardado para anunciar a versão depois de um reinício.
    private Wire.Manifesto lerManifesto() throws IOException {
        Path ficheiro = pasta.resolve("manifesto.bin");
        if (!Files.exists(ficheiro)) return null;
        try {
            return Wire.Manifesto.decode(Files.readString(ficheiro).strip());
        } catch (IllegalArgumentException exception) {
            eventos.registar("ERRO", "manifesto.bin inválido");
            return null;
        }
    }

    // DEFESA · Onde fica guardado o manifesto na réplica?
    // Troca o ficheiro apenas por uma versão maior e atualiza o heartbeat depois da escrita atómica.
    private synchronized void guardarManifesto(Wire.Manifesto recebido) throws IOException {
        if (manifesto != null && recebido.versao() <= manifesto.versao()) return;
        Ficheiros.escreverAtomico(pasta.resolve("manifesto.bin"), recebido.encode());
        manifesto = recebido;
        eventos.registar("MANIFESTO", Long.toString(recebido.versao()));
    }

    // Ecoa o envelope original, sem abrir o conteúdo cifrado.
    private void enviarManifesto(String pedido) {
        Wire.Manifesto guardado = manifesto;
        if (guardado != null) {
            ligacao.enviar(pub(new Wire.ManifestoResposta(id, pedido, guardado).encode()));
        }
    }

    // Envia um inventário com correlação de pedido ou "-" num anúncio espontâneo.
    private synchronized void enviarInventario(Ligacao atual, String pedido) throws IOException {
        atual.enviar(pub(new Wire.Inventario(id, pedido, inventario()).encode()));
    }

    // Lê exatamente o intervalo pedido e responde com o hash do nonce e dos bytes.
    private synchronized void provarPosse(Wire.PedidoPosse pedido) throws IOException, GeneralSecurityException {
        Path ficheiro = bin(pedido.chunkId());
        if (!Files.isRegularFile(ficheiro)) return;
        byte[] bytes = new byte[pedido.comprimento()];
        try (RandomAccessFile entrada = new RandomAccessFile(ficheiro.toFile(), "r")) {
            if (pedido.inicio() > entrada.length() - bytes.length) return;
            entrada.seek(pedido.inicio());
            entrada.readFully(bytes);
        }
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        sha.update(Mensagens.deB64(pedido.nonce()));
        String hash = HexFormat.of().formatHex(sha.digest(bytes));
        ligacao.enviar(pub(new Wire.Posse(id, pedido.pedido(), hash).encode()));
    }

    // Resolve o caminho local do ficheiro cifrado associado ao chunk.
    private Path bin(String chunkId) { return pasta.resolve(chunkId + ".bin"); }

    // Resolve o caminho local do cabeçalho que acompanha o binário cifrado.
    private Path hdr(String chunkId) { return pasta.resolve(chunkId + ".hdr"); }
}
