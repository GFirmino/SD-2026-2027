package tpf;

import java.io.IOException;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/** Serializa envios, reservas pendentes e ACK das escritas iniciais e reparações. */
public final class EscritaReplicada implements AutoCloseable {
    private static final class Escrita {
        final String id;
        final Sealed selado;
        final String origem;
        final Set<String> tentadas = new HashSet<>();
        final Set<String> pendentes = new HashSet<>();
        ScheduledFuture<?> prazo;
        int ronda;

        // Guarda o chunk e a origem. A origem nula identifica uma escrita inicial.
        Escrita(Sealed selado, String origem) {
            this.id = selado.id();
            this.selado = selado;
            this.origem = origem;
        }
    }

    private final ReplicaRegistry registo;
    private final Catalog catalogo;
    private final PubSubHub hub;
    private final Eventos eventos;
    private final Desafios desafios;
    private final Manifestos manifestos;
    private final Map<String, Escrita> ativas = new ConcurrentHashMap<>();
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "escrita-replicada");
        thread.setDaemon(true);
        return thread;
    });

    // Partilha o mesmo caminho de ACK entre a selagem e o reconciliador.
    EscritaReplicada(ReplicaRegistry registo, Catalog catalogo, PubSubHub hub, Eventos eventos,
                    Desafios desafios, Manifestos manifestos) {
        this.registo = registo;
        this.catalogo = catalogo;
        this.hub = hub;
        this.eventos = eventos;
        this.desafios = desafios;
        this.manifestos = manifestos;
    }

    // Enfileira um novo chunk sem manter o monitor do armazenamento durante a escrita em rede.
    public void onSelado(LeaderStore.InfoSelado chunk) {
        executor.execute(() -> iniciar(chunk));
    }

    // Enfileira um ACK já associado ao ID da ligação autenticada.
    public void onAck(String id, Mensagens.Ack ack) {
        executor.execute(() -> tratarAck(id, ack));
    }

    // Permite excluir chunks que já estão em curso da fila do reconciliador.
    boolean emCurso(String id) { return ativas.containsKey(id); }

    // Indica quantos chunks estão a aguardar ACK de reparação.
    long reparacoesEmCurso() {
        return ativas.values().stream().filter(e -> e.origem != null).count();
    }

    // Reusa o envio e o processamento de ACK com bytes locais ou obtidos por FETCH.
    void reparar(Sealed chunk, String origem) {
        executor.execute(() -> {
            if (ativas.containsKey(chunk.id())
                    || copiasParaRonda(chunk.id(), true) >= catalogo.r()) return;
            Escrita escrita = new Escrita(chunk, origem);
            ativas.put(escrita.id, escrita);
            ronda(escrita);
        });
    }

    // Gera provas enquanto o binário local está disponível e lança a escrita inicial.
    private void iniciar(LeaderStore.InfoSelado chunk) {
        if (ativas.containsKey(chunk.chunkId())
                || catalogo.copiasNaoMortas(chunk.chunkId(), registo).size() >= catalogo.r()) return;
        try {
            Sealed selado = Sealed.load(chunk.pasta(), chunk.chunkId());
            if (!catalogo.contem(chunk.chunkId())) {
                desafios.criar(chunk.chunkId(), selado.ciphertext());
                catalogo.adicionar(chunk.chunkId(), chunk.lsnDe(), chunk.lsnAte(), chunk.tamanho());
            }
            Escrita escrita = new Escrita(selado, null);
            ativas.put(escrita.id, escrita);
            ronda(escrita);
        } catch (IOException exception) {
            eventos.registar("ERRO", "selado;" + chunk.chunkId() + ";" + exception.getMessage());
        }
    }

    // DEFESA · Onde se envia o STORE?
    // Exclui cópias existentes, escolhe destinos e associa os novos ACK a esta ronda.
    private void ronda(Escrita escrita) {
        escrita.ronda++;
        String id = escrita.id;
        int faltam = catalogo.r() - copiasParaRonda(id, escrita.origem != null);
        if (faltam <= 0) {
            terminar(escrita);
            return;
        }

        Set<String> excluir = new HashSet<>(escrita.tentadas);
        excluir.addAll(catalogo.copias(id));
        if (escrita.origem != null) {
            for (ReplicaRegistry.Vista vista : registo.vistas()) {
                if (vista.estado() != ReplicaRegistry.EstadoReplica.VIVA) excluir.add(vista.id());
            }
        }

        var escolhidas = registo.reserveAndChoose(id, escrita.selado.size(), faltam, excluir);
        if (escolhidas.size() < faltam) {
            eventos.registar("SUBREPLICADO", id + ";" + (catalogo.r() - faltam) + ";" + catalogo.r());
        }
        if (escolhidas.isEmpty()) {
            terminar(escrita);
            return;
        }
        String mensagem = mensagemStore(escrita.selado);
        for (String replica : escolhidas) {
            escrita.tentadas.add(replica);
            if (hub.publish(Wire.topicoReplica(replica), mensagem) == 0) {
                registo.libertar(replica, escrita.selado.size());
                continue;
            }
            escrita.pendentes.add(replica);
            eventos.registar("STORE", id + ";" + replica + ";" + escrita.selado.size());
            if (escrita.origem != null) {
                eventos.registar("REPARACAO", id + ";" + escrita.origem + ";" + replica);
            }
        }
        escrita.prazo = executor.schedule(() -> expirar(escrita), Wire.ACK_TIMEOUT_MS, TimeUnit.MILLISECONDS);
    }

    // Usa o mesmo critério do reconciliador, incluindo a falha 4 nas rondas de reparação.
    private int copiasParaRonda(String chunk, boolean reparacao) {
        if (!reparacao || !Boolean.getBoolean("tpf.falha4")) return catalogo.copiasNaoMortas(chunk, registo).size();
        var confirmadas = catalogo.copias(chunk);
        return (int) registo.vistas().stream().filter(v -> v.estado() == ReplicaRegistry.EstadoReplica.VIVA)
                .filter(v -> confirmadas.contains(v.id())).count();
    }

    // Reconstrói o cabeçalho original e prepara a mensagem STORE da escrita inicial ou reparação.
    private static String mensagemStore(Sealed selado) {
        String hdr = selado.keyVersion() + ";" + Mensagens.b64(selado.salt()) + ";"
                + Mensagens.b64(selado.nonce()) + "\n";
        return new Mensagens.Store(selado.id(), Mensagens.b64(hdr.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                Mensagens.b64(selado.ciphertext())).formatar();
    }

    // DEFESA · Onde se valida um ACK?
    // Confirma apenas o que corresponde a um STORE pendente enviado ao mesmo ID autenticado.
    private void tratarAck(String id, Mensagens.Ack ack) {
        Escrita escrita = ativas.get(ack.chunkId());
        if (!id.equals(ack.id()) || !ack.chunkId().equals(ack.sha256())
                || escrita == null || !escrita.pendentes.contains(id)) {
            eventos.registar("ACK-REJEITADO", ack.chunkId() + ";" + id);
            return;
        }

        try {
            EntradaCatalogo.Estado antes = catalogo.entrada(escrita.id).estado();
            EntradaCatalogo.Estado depois = catalogo.confirmar(escrita.id, id);
            escrita.pendentes.remove(id);
            if (depois == null) {
                registo.libertar(id, escrita.selado.size());
            } else {
                registo.confirmarReserva(id, escrita.selado.size());
                eventos.registar("ACK", escrita.id + ";" + id);
            }
            if (depois == EntradaCatalogo.Estado.DURAVEL && antes != depois) {
                eventos.registar("DURAVEL", escrita.id);
                manifestos.publicar();
            }
            if (catalogo.copiasNaoMortas(escrita.id, registo).size() >= catalogo.r()
                    || (escrita.origem != null && escrita.pendentes.isEmpty())) {
                terminar(escrita);
            }
        } catch (IOException exception) {
            eventos.registar("ERRO", "catálogo;" + exception.getMessage());
        }
    }

    // Liberta o espaço pendente e, na escrita inicial, tenta outros destinos até ao limite.
    private void expirar(Escrita escrita) {
        if (ativas.get(escrita.id) != escrita) return;
        libertar(escrita);
        if (escrita.origem != null || escrita.ronda >= Wire.MAX_RONDAS) {
            terminar(escrita);
        } else {
            ronda(escrita);
        }
    }

    // Liberta apenas as reservas cujos ACK não foram aceites.
    private void libertar(Escrita escrita) {
        for (String replica : escrita.pendentes) registo.libertar(replica, escrita.selado.size());
        escrita.pendentes.clear();
    }

    // Cancela o prazo e retira o chunk da lista de escritas em curso.
    private void terminar(Escrita escrita) {
        if (escrita.prazo != null) escrita.prazo.cancel(false);
        libertar(escrita);
        ativas.remove(escrita.id, escrita);
    }

    // Fecha o executor da escrita replicada.
    @Override
    public void close() {
        executor.shutdownNow();
    }
}
