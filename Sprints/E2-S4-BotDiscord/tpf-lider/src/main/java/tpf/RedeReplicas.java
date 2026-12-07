package tpf;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Ciclo de vida da replicação. É o mesmo com Discord ou num ensaio local. */
final class RedeReplicas implements AutoCloseable {
    private record Sonda(String pedido, long inicio) { }

    final Catalog catalogo;
    final ReplicaRegistry registo;
    final PubSubHub hub;
    final Recovery recovery;
    final Reconciler reconciler;
    private final Path pasta;
    private final FileChannel bloqueio;
    private final Eventos eventos;
    private final Pedidos pedidos;
    private final Manifestos manifestos;
    private final Desafios desafios;
    private final EscritaReplicada escrita;
    private final Map<String, Sonda> sondas = new ConcurrentHashMap<>();
    private final Map<String, List<String>> inventariosDeArranque = new ConcurrentHashMap<>();
    private final AtomicBoolean fechada = new AtomicBoolean();
    private final ScheduledExecutorService estados = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "estado-replicas");
        thread.setDaemon(true);
        return thread;
    });
    private volatile boolean ativa;
    private LeaderStore store;

    // Obtém exclusão antes de criar a chave ou tentar restaurar os ficheiros.
    static RedeReplicas abrir(Path pasta, int porto) throws IOException, InterruptedException {
        Files.createDirectories(pasta);
        FileChannel canal = FileChannel.open(pasta.resolve("processo-lider.lock"), StandardOpenOption.CREATE,
                StandardOpenOption.WRITE);
        RedeReplicas rede = null;
        try {
            FileLock lock = canal.tryLock();
            if (lock == null) throw new IOException("Já existe um líder nesta pasta.");
            boolean recuperar = Files.exists(pasta.resolve("master.key")) && !Files.exists(pasta.resolve(Wire.FICHEIRO_CATALOGO));
            rede = new RedeReplicas(pasta, porto, canal);
            rede.arrancar(recuperar);
            return rede;
        } catch (IOException | InterruptedException | RuntimeException exception) {
            if (rede != null) rede.close();
            else canal.close();
            if (exception instanceof OverlappingFileLockException) throw new IOException("Já existe um líder nesta pasta.", exception);
            throw exception;
        }
    }

    // Constrói os serviços antes de aceitar mensagens das réplicas.
    private RedeReplicas(Path pasta, int porto, FileChannel bloqueio) throws IOException {
        this.pasta = pasta;
        this.bloqueio = bloqueio;
        eventos = new Eventos(pasta.resolve("eventos-lider.txt"));
        registo = new ReplicaRegistry(eventos);
        catalogo = new Catalog(pasta.resolve(Wire.FICHEIRO_CATALOGO));
        Path chave = pasta.resolve("master.key");
        if (!Files.exists(chave) && Files.isDirectory(pasta.resolve("selados"))) {
            try (var ficheiros = Files.list(pasta.resolve("selados"))) {
                if (ficheiros.anyMatch(path -> path.toString().endsWith(".bin"))) {
                    throw new IOException("Falta a chave mestra dos chunks locais");
                }
            }
        }

        ChunkCrypto crypto = new ChunkCrypto(MasterKey.loadOrCreate(chave));
        hub = new PubSubHub(porto, pasta.resolve(Wire.FICHEIRO_REPLICAS), eventos);
        pedidos = new Pedidos(hub);
        manifestos = new Manifestos(pasta, catalogo, crypto, hub, registo, eventos);
        desafios = new Desafios(pasta);
        escrita = new EscritaReplicada(registo, catalogo, hub, eventos, desafios, manifestos);
        recovery = new Recovery(pasta, catalogo, registo, hub, pedidos, manifestos, crypto, desafios, eventos);
        reconciler = new Reconciler(pasta, catalogo, registo, hub, pedidos, escrita, recovery, manifestos, desafios, eventos);
    }

    // DEFESA · Onde arranca o hub das réplicas?
    // Abre primeiro as ligações e recupera o disco, se necessário, antes de aceitar novas escritas.
    private void arrancar(boolean recuperar) throws IOException, InterruptedException {
        hub.setOuvinte(this::fromReplica);
        hub.start();
        if (!hub.aguardarArranque(Wire.ACK_TIMEOUT_MS)) throw new IOException("O hub não começou a escutar");
        long passo = Math.max(1, Wire.PERIODO_HB_MS / 2);
        estados.scheduleAtFixedRate(() -> registo.atualizarEstados(System.currentTimeMillis()),
                passo, passo, TimeUnit.MILLISECONDS);

        if (recuperar) recovery.recuperarTudo();
        store = new LeaderStore(pasta);
        for (LeaderStore.InfoSelado chunk : store.aoSelar(escrita::onSelado)) {
            if (!catalogo.contem(chunk.chunkId())) {
                desafios.criar(chunk.chunkId(), Sealed.load(chunk.pasta(), chunk.chunkId()).ciphertext());
                catalogo.adicionar(chunk.chunkId(), chunk.lsnDe(), chunk.lsnAte(), chunk.tamanho());
                escrita.onSelado(chunk);
            }
        }
        catalogo.gravarAtomico();
        synchronized (inventariosDeArranque) {
            ativa = true;
            if (!recuperar) inventariosDeArranque.forEach(reconciler::onInventario);
            inventariosDeArranque.clear();
        }
        reconciler.arrancar();
    }

    // Devolve o armazenamento apenas depois de a rede e a recuperação estarem prontas.
    LeaderStore store() { return store; }

    // DEFESA · Onde chegam as mensagens das réplicas?
    // Encaminha mensagens cujo ID já foi validado pelo hub e despacha respostas por pedido.
    private void fromReplica(String id, String mensagem) {
        try {
            switch (Mensagens.tipo(mensagem)) {
                case Mensagens.HB -> heartbeat(id, Mensagens.Heartbeat.parse(mensagem));
                case Mensagens.ACK -> escrita.onAck(id, Mensagens.Ack.parse(mensagem));
                case Mensagens.INVENTARIO -> receberInventario(Wire.Inventario.decode(mensagem));
                case Wire.DATA -> {
                    Wire.Data data = Wire.Data.decode(mensagem);
                    pedidos.receber(Wire.DATA, id, data.pedido(), data);
                }
                case Wire.MANIFESTO -> {
                    Wire.ManifestoResposta resposta = Wire.ManifestoResposta.decode(mensagem);
                    pedidos.receber(Wire.MANIFESTO, id, resposta.pedido(), resposta);
                }
                case Wire.POSSE -> {
                    Wire.Posse resposta = Wire.Posse.decode(mensagem);
                    pedidos.receber(Wire.POSSE, id, resposta.pedido(), resposta);
                }
                case Wire.HB_RESPOSTA -> responderSonda(id, Mensagens.campos(mensagem, 3)[2]);
                default -> eventos.registar("ERRO", "tipo desconhecido;" + id + ";" + Mensagens.tipo(mensagem));
            }
        } catch (IllegalArgumentException exception) {
            eventos.registar("ERRO", "mensagem inválida;" + id + ";" + exception.getMessage());
        }
    }

    // Atualiza atividade, trata o regresso e mede a ida e volta sem comparar relógios de PCs.
    private void heartbeat(String id, Mensagens.Heartbeat hb) {
        boolean regressou = registo.estado(id) == ReplicaRegistry.EstadoReplica.MORTA;
        registo.onHeartbeat(hb);
        long agora = System.nanoTime();
        Sonda sonda = sondas.compute(id, (chave, anterior) ->
                anterior != null && agora - anterior.inicio() < TimeUnit.MILLISECONDS.toNanos(Wire.ACK_TIMEOUT_MS)
                        ? anterior : new Sonda(UUID.randomUUID().toString(), agora));
        if (sonda.inicio() == agora) hub.publish(Wire.topicoReplica(id), Wire.HB_PEDIDO + ";" + sonda.pedido());
        if (ativa) {
            if (regressou) reconciler.pedirInventario(id);
            manifestos.atualizarReplica(id, hb.versaoManifesto());
        }
    }

    // Aceita a resposta apenas para a sonda de heartbeat mais recente desta réplica.
    private void responderSonda(String id, String pedido) {
        Sonda sonda = sondas.get(id);
        if (sonda != null && sonda.pedido().equals(pedido) && sondas.remove(id, sonda)) {
            registo.medir(id, System.nanoTime() - sonda.inicio());
        }
    }

    // Guarda anúncios espontâneos durante o arranque e correlaciona respostas a pedidos ativos.
    private void receberInventario(Wire.Inventario inventario) {
        if (!"-".equals(inventario.pedido())) {
            pedidos.receber(Mensagens.INVENTARIO, inventario.replica(), inventario.pedido(), inventario);
            return;
        }
        synchronized (inventariosDeArranque) {
            if (ativa) reconciler.onInventario(inventario.replica(), inventario.chunkIds());
            else inventariosDeArranque.put(inventario.replica(), inventario.chunkIds());
        }
    }

    // Fecha cada executor e liberta o bloqueio mesmo quando o líder está a meio do arranque.
    @Override
    public void close() {
        if (!fechada.compareAndSet(false, true)) return;
        ativa = false;
        reconciler.close();
        estados.shutdownNow();
        try {
            if (store != null) store.close();
        } catch (IOException exception) {
            eventos.registar("ERRO", "fecho;" + exception.getMessage());
        }
        escrita.close();
        boolean interrompida = Thread.interrupted();
        try {
            hub.stop(1000);
        } catch (InterruptedException exception) {
            interrompida = true;
        } finally {
            try {
                bloqueio.close();
            } catch (IOException exception) {
                eventos.registar("ERRO", "bloqueio;" + exception.getMessage());
            }
            if (interrompida) Thread.currentThread().interrupt();
        }
    }
}
