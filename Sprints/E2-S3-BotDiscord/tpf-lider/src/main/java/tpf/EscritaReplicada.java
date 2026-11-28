package tpf;

import java.io.IOException;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;

/**
 * Caminho de escrita replicada: chunk selado -> STORE em R réplicas -> ACK -> catálogo.
 * Todo o estado das escritas em curso só é usado pela thread "escrita-replicada";
 * os ACK que chegam pelo WebSocket e os timeouts são enfileirados nessa thread.
 */
public class EscritaReplicada implements AutoCloseable {

    // Uma escrita em curso de um chunk.
    private static final class Escrita {
        final LeaderStore.InfoSelado chunk;
        final Set<String> tentadas = new HashSet<>();
        final Set<String> pendentes = new HashSet<>();
        int ronda;
        ScheduledFuture<?> timeout;

        Escrita(LeaderStore.InfoSelado chunk) {
            this.chunk = chunk;
        }
    }

    private final ReplicaRegistry registry;
    private final Catalog catalog;
    private final PubSubHub hub;
    private final Eventos eventos;
    private final int r;
    private final long ackTimeoutMs;
    private final int maxRondas;
    private final Map<String, Escrita> ativas = new HashMap<>();
    // Réplicas que receberam STORE de cada chunk, mesmo depois de a escrita terminar (ACK atrasados).
    private final Map<String, Set<String>> enviados = new HashMap<>();
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "escrita-replicada");
        thread.setDaemon(true);
        return thread;
    });

    public EscritaReplicada(ReplicaRegistry registry, Catalog catalog, PubSubHub hub, Eventos eventos) {
        this(registry, catalog, hub, eventos, Wire.R, Wire.ACK_TIMEOUT_MS, Wire.MAX_RONDAS);
    }

    EscritaReplicada(ReplicaRegistry registry, Catalog catalog, PubSubHub hub, Eventos eventos,
                     int r, long ackTimeoutMs, int maxRondas) {
        this.registry = registry;
        this.catalog = catalog;
        this.hub = hub;
        this.eventos = eventos;
        this.r = r;
        this.ackTimeoutMs = ackTimeoutMs;
        this.maxRondas = maxRondas;
    }

    // Chamado pelo LeaderStore (dentro do seu monitor): só enfileira.
    public void onSelado(LeaderStore.InfoSelado chunk) {
        executor.execute(() -> iniciar(chunk));
    }

    // Chamado pelo hub com o id autenticado da ligação que enviou o ACK.
    public void onAck(String idAutenticado, Mensagens.Ack ack) {
        executor.execute(() -> tratarAck(idAutenticado, ack));
    }

    private void iniciar(LeaderStore.InfoSelado chunk) {
        if (ativas.containsKey(chunk.chunkId())) return;
        try {
            catalog.adicionar(chunk.chunkId(), chunk.lsnDe(), chunk.lsnAte(), chunk.tamanho());
        } catch (IOException exception) {
            eventos.registar("ERRO", "catálogo: " + exception.getMessage());
            return;
        }
        if (catalog.copias(chunk.chunkId()).size() >= r) return;
        Escrita escrita = new Escrita(chunk);
        escrita.tentadas.addAll(catalog.copias(chunk.chunkId()));
        ativas.put(chunk.chunkId(), escrita);
        ronda(escrita);
    }

    // Uma ronda: escolhe réplicas ainda não tentadas para as cópias em falta e envia STORE.
    private void ronda(Escrita escrita) {
        escrita.ronda++;
        String chunkId = escrita.chunk.chunkId();
        int confirmadas = catalog.copias(chunkId).size();
        if (escrita.ronda > 1) eventos.registar("RONDA", chunkId + " " + escrita.ronda);

        List<String> escolhidas = registry.reserveAndChoose(chunkId, escrita.chunk.tamanho(),
                r - confirmadas, Set.copyOf(escrita.tentadas));
        if (confirmadas + escolhidas.size() < r) {
            eventos.registar("SUBREPLICADO", chunkId + " " + (confirmadas + escolhidas.size()) + "/" + r);
        }

        String store;
        try {
            store = mensagemStore(escrita.chunk);
        } catch (IOException exception) {
            eventos.registar("ERRO", "não foi possível ler " + chunkId + ": " + exception.getMessage());
            escolhidas.forEach(id -> registry.libertar(id, escrita.chunk.tamanho()));
            ativas.remove(chunkId);
            return;
        }
        for (String id : escolhidas) {
            escrita.tentadas.add(id);
            escrita.pendentes.add(id);
            enviados.computeIfAbsent(chunkId, c -> new HashSet<>()).add(id);
            hub.publish(Wire.topicoReplica(id), store);
            eventos.registar("STORE", chunkId + " -> " + id);
        }
        escrita.timeout = executor.schedule(() -> expirar(escrita), ackTimeoutMs, TimeUnit.MILLISECONDS);
    }

    private String mensagemStore(LeaderStore.InfoSelado chunk) throws IOException {
        byte[] hdr = Files.readAllBytes(chunk.pasta().resolve(chunk.chunkId() + ".hdr"));
        byte[] bin = Files.readAllBytes(chunk.pasta().resolve(chunk.chunkId() + ".bin"));
        return new Mensagens.Store(chunk.chunkId(), Mensagens.b64(hdr), Mensagens.b64(bin)).formatar();
    }

    // Um ACK só conta se o hash for o chunkId, o id for o da ligação e essa réplica tiver recebido o STORE.
    private void tratarAck(String idAutenticado, Mensagens.Ack ack) {
        String chunkId = ack.chunkId();
        Escrita escrita = ativas.get(chunkId);
        String motivo = null;
        if (!ack.id().equals(idAutenticado)) motivo = "id " + ack.id() + " diferente da ligação " + idAutenticado;
        else if (!ack.sha256().equals(chunkId)) motivo = "hash diferente do chunkId";
        else if (!enviados.getOrDefault(chunkId, Set.of()).contains(idAutenticado)) motivo = "sem STORE deste chunk";
        if (motivo != null) {
            eventos.registar("ACK-REJEITADO", chunkId + " " + idAutenticado + " " + motivo);
            return;
        }

        if (escrita != null && escrita.pendentes.remove(idAutenticado)) registry.confirmarReserva(idAutenticado, escrita.chunk.tamanho());
        EntradaCatalogo.Estado antes = estadoNoCatalogo(chunkId);
        EntradaCatalogo.Estado depois;
        try {
            depois = catalog.confirmar(chunkId, idAutenticado);
        } catch (IOException exception) {
            eventos.registar("ERRO", "catálogo: " + exception.getMessage());
            return;
        }
        if (depois == null) return;
        eventos.registar("ACK", chunkId + " " + idAutenticado);
        if (antes != EntradaCatalogo.Estado.DURAVEL && depois == EntradaCatalogo.Estado.DURAVEL) {
            eventos.registar("DURAVEL", chunkId);
        }
        if (escrita != null && catalog.copias(chunkId).size() >= r) terminar(escrita);
    }

    private EntradaCatalogo.Estado estadoNoCatalogo(String chunkId) {
        for (EntradaCatalogo e : catalog.entradas()) if (e.chunkId().equals(chunkId)) return e.estado();
        return null;
    }

    // ACK_TIMEOUT_MS: liberta as reservas pendentes e tenta outra ronda, mesmo que já seja DURAVEL.
    private void expirar(Escrita escrita) {
        String chunkId = escrita.chunk.chunkId();
        if (ativas.get(chunkId) != escrita) return;
        for (String id : escrita.pendentes) registry.libertar(id, escrita.chunk.tamanho());
        escrita.pendentes.clear();
        if (catalog.copias(chunkId).size() >= r || escrita.ronda >= maxRondas) {
            terminar(escrita);
        } else {
            ronda(escrita);
        }
    }

    private void terminar(Escrita escrita) {
        if (escrita.timeout != null) escrita.timeout.cancel(false);
        for (String id : escrita.pendentes) registry.libertar(id, escrita.chunk.tamanho());
        escrita.pendentes.clear();
        ativas.remove(escrita.chunk.chunkId(), escrita);
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }
}
