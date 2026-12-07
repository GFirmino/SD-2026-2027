package tpf;

import java.io.IOException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

final class Reconciler implements AutoCloseable {
    record Estado(long manifesto, long menos, long iguais, long mais, long reparacoes) { }
    private record Posse(String chunk, String replica) { }

    private final Path selados;
    private final Catalog catalogo;
    private final ReplicaRegistry registo;
    private final PubSubHub hub;
    private final Pedidos pedidos;
    private final EscritaReplicada escrita;
    private final Recovery recovery;
    private final Manifestos manifestos;
    private final Desafios desafios;
    private final Eventos eventos;
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "reconciliador");
        thread.setDaemon(true);
        return thread;
    });

    // Liga as operações periódicas às estruturas partilhadas do líder.
    Reconciler(Path pasta, Catalog catalogo, ReplicaRegistry registo, PubSubHub hub, Pedidos pedidos,
               EscritaReplicada escrita, Recovery recovery, Manifestos manifestos, Desafios desafios, Eventos eventos) {
        this.selados = pasta.resolve("selados");
        this.catalogo = catalogo;
        this.registo = registo;
        this.hub = hub;
        this.pedidos = pedidos;
        this.escrita = escrita;
        this.recovery = recovery;
        this.manifestos = manifestos;
        this.desafios = desafios;
        this.eventos = eventos;
    }

    // Agenda rondas sem sobreposição. Um erro numa ronda não cancela as seguintes.
    void arrancar() {
        executor.scheduleWithFixedDelay(() -> executar(this::ronda), 0, Wire.RECONCILIACAO_MS, TimeUnit.MILLISECONDS);
    }

    // DEFESA · Onde corre a ronda de reconciliação?
    // Mantém a ordem da ficha: repõe, remove excesso, desafia e publica.
    void ronda() throws IOException, InterruptedException {
        repararSubreplicados();
        removerExcesso();
        desafiarPosse();
        manifestos.publicar();
    }

    // DEFESA · Onde se reparam cópias perdidas?
    // Ordena os chunks mais expostos primeiro e limita o número tratado por ronda.
    private void repararSubreplicados() throws IOException, InterruptedException {
        Map<String, Integer> prioridades = new HashMap<>();
        List<EntradaCatalogo> fila = new ArrayList<>();
        for (EntradaCatalogo entrada : catalogo.entradas()) {
            int copias = contarParaReparar(entrada.chunkId());
            if (copias >= catalogo.r()) continue;
            eventos.registar("SUBREPLICADO", entrada.chunkId() + ";" + copias + ";" + catalogo.r());
            if (!escrita.emCurso(entrada.chunkId())) {
                prioridades.put(entrada.chunkId(), copias);
                fila.add(entrada);
            }
        }

        fila.sort(Comparator.comparingInt((EntradaCatalogo e) -> prioridades.get(e.chunkId()))
                .thenComparingLong(EntradaCatalogo::lsnDe));

        int n = 0;
        for (EntradaCatalogo entrada : fila) {
            if (n++ >= Wire.REPARACOES_POR_RONDA) break;
            if (registo.vistas().stream().noneMatch(v -> v.estado() == ReplicaRegistry.EstadoReplica.VIVA
                    && !entrada.replicas().contains(v.id()) && hub.ligada(v.id())
                    && v.quota() - v.usados() - v.reservados() >= entrada.tamanho() + Wire.MARGEM_BYTES)) continue;
            reparar(entrada);
        }
    }

    // Usa a cópia local verificada ou pede uma cópia por FETCH a uma réplica viva.
    private void reparar(EntradaCatalogo entrada) throws IOException, InterruptedException {
        try {
            Sealed local = Sealed.load(selados, entrada.chunkId());
            if (local.size() == entrada.tamanho() && local.id().equals(ChunkCrypto.hash(local.ciphertext()))) {
                escrita.reparar(local, "selados");
                return;
            }
        } catch (IOException | GeneralSecurityException ignored) {
            // O caminho de reparação continua com as réplicas.
        }

        List<String> vivas = registo.vistas().stream()
                .filter(v -> v.estado() == ReplicaRegistry.EstadoReplica.VIVA && entrada.replicas().contains(v.id()))
                .map(ReplicaRegistry.Vista::id).toList();
        Recovery.Obtencao obtido = recovery.pedirChunk(entrada, vivas, false);
        for (String id : obtido.corrompidas()) recovery.invalidar(entrada.chunkId(), id);
        if (obtido.selado() != null) escrita.reparar(obtido.selado(), obtido.origem());
    }

    // A falha 4 exclui SUSPEITA desta contagem para demonstrar reparações prematuras.
    private int contarParaReparar(String chunk) {
        if (!Boolean.getBoolean("tpf.falha4")) return catalogo.copiasNaoMortas(chunk, registo).size();
        List<String> confirmadas = catalogo.copias(chunk);
        return (int) registo.vistas().stream().filter(v -> v.estado() == ReplicaRegistry.EstadoReplica.VIVA)
                .filter(v -> confirmadas.contains(v.id())).count();
    }

    // DEFESA · Onde se removem as cópias em excesso?
    // Escolhe primeiro o destino com menos bytes livres entre as réplicas ligadas.
    private void removerExcesso() throws IOException {
        List<ReplicaRegistry.Vista> ordenadas = registo.vistas().stream()
                .filter(v -> v.estado() != ReplicaRegistry.EstadoReplica.MORTA && hub.ligada(v.id()))
                .sorted(Comparator.comparingLong(v -> v.quota() - v.usados() - v.reservados())).toList();
        for (EntradaCatalogo entrada : catalogo.entradas()) {
            if (entrada.estado() != EntradaCatalogo.Estado.DURAVEL || escrita.emCurso(entrada.chunkId())) continue;
            synchronized (catalogo) {
                List<String> copias = catalogo.copiasNaoMortas(entrada.chunkId(), registo);
                int excesso = copias.size() - catalogo.r();
                if (excesso <= 0) continue;
                eventos.registar("EXCESSO", entrada.chunkId() + ";" + copias.size());
                for (ReplicaRegistry.Vista vista : ordenadas) {
                    if (excesso == 0) break;
                    if (!copias.contains(vista.id())) continue;
                    if (hub.publish(Wire.topicoReplica(vista.id()), new Wire.Delete(entrada.chunkId()).encode()) > 0) {
                        catalogo.removerReplica(entrada.chunkId(), vista.id());
                        eventos.registar("REMOVIDO", entrada.chunkId() + ";" + vista.id());
                        excesso--;
                    }
                }
            }
        }
    }

    // DEFESA · Onde se verifica a prova de posse recebida?
    // Seleciona um par ao acaso e retira a cópia que falhar no prazo ou no digest.
    private void desafiarPosse() throws IOException, InterruptedException {
        Set<String> vivas = new HashSet<>();
        for (ReplicaRegistry.Vista vista : registo.vistas()) {
            if (vista.estado() == ReplicaRegistry.EstadoReplica.VIVA && hub.ligada(vista.id())) vivas.add(vista.id());
        }
        List<Posse> elegiveis = new ArrayList<>();
        for (EntradaCatalogo entrada : catalogo.entradas()) {
            if (!desafios.disponivel(entrada.chunkId())) continue;
            for (String id : entrada.replicas()) {
                if (vivas.contains(id)) elegiveis.add(new Posse(entrada.chunkId(), id));
            }
        }
        if (elegiveis.isEmpty()) return;
        Posse escolhido = elegiveis.get(ThreadLocalRandom.current().nextInt(elegiveis.size()));
        Desafios.Desafio desafio = desafios.consumir(escolhido.chunk());
        if (desafio == null) return;
        Pedidos.Resposta resposta = pedidos.pedir(Wire.POSSE, escolhido.replica(),
                p -> new Wire.PedidoPosse(p, escolhido.chunk(), desafio.inicio(), desafio.comprimento(), desafio.nonce()).encode());
        if (resposta == null || !desafio.esperado().equals(((Wire.Posse) resposta.valor()).hash())) {
            eventos.registar("POSSE_FALHOU", escolhido.chunk() + ";" + escolhido.replica());
            recovery.invalidar(escolhido.chunk(), escolhido.replica());
        } else {
            eventos.registar("POSSE_OK", escolhido.chunk() + ";" + escolhido.replica());
        }
    }

    // Enfileira inventários espontâneos sem bloquear o worker WebSocket.
    void onInventario(String replica, List<String> ids) {
        executor.execute(() -> executar(() -> aplicarInventario(replica, ids)));
    }

    // Pede um inventário no regresso de uma réplica que recuperou a rede sem nova sessão.
    void pedirInventario(String replica) {
        executor.execute(() -> executar(() -> {
            Pedidos.Resposta resposta = pedidos.pedir(Mensagens.INVENTARIO, replica,
                    p -> new Wire.PedidoInventario(p).encode());
            if (resposta != null) aplicarInventario(replica, ((Wire.Inventario) resposta.valor()).chunkIds());
        }));
    }

    // DEFESA · Onde se sincroniza um inventário com o catálogo?
    // Acrescenta cópias conhecidas, remove ausências confirmadas e manda apagar IDs desconhecidos.
    private void aplicarInventario(String replica, List<String> ids) throws IOException {
        Set<String> presentes = Set.copyOf(ids);
        eventos.registar("INVENTARIO", replica + ";" + presentes.size());
        for (EntradaCatalogo entrada : catalogo.entradas()) {
            if (!presentes.contains(entrada.chunkId()) && !escrita.emCurso(entrada.chunkId())
                    && catalogo.removerReplica(entrada.chunkId(), replica)) {
                eventos.registar("INVENTARIO_AUSENTE", entrada.chunkId() + ";" + replica);
            }
        }
        for (String id : presentes) {
            if (!catalogo.contem(id)) {
                hub.publish(Wire.topicoReplica(replica), new Wire.Delete(id).encode());
                eventos.registar("REMOVIDO", id + ";" + replica + ";desconhecido");
            } else {
                EntradaCatalogo.Estado antes = catalogo.entrada(id).estado();
                EntradaCatalogo.Estado depois = catalogo.adicionarReplica(id, replica);
                if (depois == EntradaCatalogo.Estado.DURAVEL && antes != depois) {
                    eventos.registar("DURAVEL", id);
                    manifestos.publicar();
                }
            }
        }
    }

    // Muda o alvo das próximas rondas e deixa a alteração no log para o ArquivoCheck.
    void configurarR(int r) {
        catalogo.configurarR(r);
        eventos.registar("CONFIG_R", Integer.toString(r));
    }

    // Resume número de cópias utilizáveis em cada um dos três grupos de /estado.
    Estado estado() {
        long menos = 0, iguais = 0, mais = 0;
        int alvo = catalogo.r();
        for (EntradaCatalogo entrada : catalogo.entradas()) {
            int copias = catalogo.copiasNaoMortas(entrada.chunkId(), registo).size();
            if (copias < alvo) menos++;
            else if (copias == alvo) iguais++;
            else mais++;
        }
        return new Estado(manifestos.versao(), menos, iguais, mais, escrita.reparacoesEmCurso());
    }

    @FunctionalInterface
    private interface Operacao {
        // Executa uma operação que pode gravar ficheiros ou aguardar mensagens da rede.
        void correr() throws IOException, InterruptedException;
    }

    // Mantém a reconciliação operacional depois de erros de I/O, preservando interrupções.
    private void executar(Operacao operacao) {
        try {
            operacao.correr();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException exception) {
            eventos.registar("ERRO", "reconciliador;" + exception.getMessage());
        }
    }

    // Interrompe rondas e pedidos ainda em espera.
    @Override
    public void close() {
        executor.shutdownNow();
    }
}
