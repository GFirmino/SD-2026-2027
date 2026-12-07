package tpf;

import java.util.*;

/**
 * Estado, quota, usados e reservas de cada réplica.
 * Todos os métodos usam o monitor desta instância: HB (WebSocket), temporizador, escrita replicada e /estado.
 */
public class ReplicaRegistry {

    public enum EstadoReplica { VIVA, SUSPEITA, MORTA }

    private static final class Replica {
        final String id;
        final HeartbeatMonitor monitor;
        EstadoReplica estado = EstadoReplica.VIVA;
        long quota;
        long usados;
        long reservados;
        long latencia = Long.MAX_VALUE;

        // Inicializa a identificação da réplica e o instante usado pelo monitor de heartbeats.
        Replica(String id, long agora) {
            this.id = id;
            this.monitor = new HeartbeatMonitor(agora);
        }

        // Calcula a capacidade disponível descontando tanto os bytes usados como os reservados.
        long livre() {
            return quota - usados - reservados;
        }
    }

    public record Vista(String id, EstadoReplica estado, long usados, long quota, long reservados, long ultimoHb) { }

    private final Map<String, Replica> replicas = new TreeMap<>();
    private final Eventos eventos;
    private final double alfa;

    // Inicia o registo com o peso de colocação definido em Wire.
    public ReplicaRegistry(Eventos eventos) {
        this(eventos, Wire.ALFA);
    }

    // Guarda o destino dos eventos e o valor de alfa aplicado na escolha das réplicas.
    ReplicaRegistry(Eventos eventos, double alfa) {
        this.eventos = eventos;
        this.alfa = alfa;
    }

    // Processa o heartbeat com o instante atual do líder.
    public synchronized void onHeartbeat(Mensagens.Heartbeat hb) {
        onHeartbeat(hb, System.currentTimeMillis());
    }

    // Cria ou atualiza a réplica, corrige a ocupação anunciada e marca-a VIVA.
    synchronized void onHeartbeat(Mensagens.Heartbeat hb, long agora) {
        Replica replica = replicas.get(hb.id());
        if (replica == null) {
            replica = new Replica(hb.id(), agora);
            replicas.put(hb.id(), replica);
            eventos.registar("ESTADO", hb.id() + " NOVA -> VIVA");
        }
        replica.quota = hb.quota();
        replica.usados = hb.usados();
        replica.monitor.registar(agora);
        mudarEstado(replica, EstadoReplica.VIVA);
    }

    // Aplica os prazos de heartbeat a todas as réplicas conhecidas.
    public synchronized void atualizarEstados(long agora) {
        for (Replica replica : replicas.values()) mudarEstado(replica, replica.monitor.estado(agora));
    }

    // Atualiza o estado de uma réplica e regista um evento apenas quando há transição.
    private void mudarEstado(Replica replica, EstadoReplica novo) {
        if (replica.estado == novo) return;
        if (replica.estado == EstadoReplica.MORTA && novo == EstadoReplica.VIVA) eventos.registar("REGRESSO", replica.id);
        eventos.registar("ESTADO", replica.id + " " + replica.estado + " -> " + novo);
        replica.estado = novo;
    }

    // /replica-remover: deixa de contar para a colocação.
    public synchronized void remover(String id) {
        replicas.remove(id);
    }

    // DEFESA · Onde se escolhem as réplicas e se reserva espaço?
    /**
     * Escolhe e reserva na mesma secção sincronizada: dois chunks selados ao mesmo tempo
     * veem as reservas um do outro e não ultrapassam o espaço livre de uma réplica.
     */
    public synchronized List<String> reserveAndChoose(String chunkId, long tamanho, int count, Set<String> exclude) {
        List<Placement.Candidata> candidatas = new ArrayList<>();
        for (Replica replica : replicas.values()) {
            if (replica.estado != EstadoReplica.MORTA) candidatas.add(new Placement.Candidata(replica.id, replica.livre()));
        }
        List<String> escolhidas = Placement.choose(chunkId, tamanho, count, candidatas, exclude, alfa);
        if (!Boolean.getBoolean("tpf.falha1")) {
            for (String id : escolhidas) replicas.get(id).reservados += tamanho;
        }
        return escolhidas;
    }

    // ACK válido: o espaço passa de reservado a usado até o próximo HB trazer o valor real.
    public synchronized void confirmarReserva(String replica, long tamanho) {
        Replica r = replicas.get(replica);
        if (r == null) return;
        r.reservados = Math.max(0, r.reservados - tamanho);
        r.usados += tamanho;
    }

    // ACK_TIMEOUT_MS sem resposta: liberta a reserva.
    public synchronized void libertar(String replica, long tamanho) {
        Replica r = replicas.get(replica);
        if (r != null) r.reservados = Math.max(0, r.reservados - tamanho);
    }

    // Consulta a classificação atual de uma réplica que já enviou heartbeat.
    public synchronized EstadoReplica estado(String id) {
        Replica replica = replicas.get(id);
        return replica == null ? null : replica.estado;
    }

    // Regista a duração de uma sonda de heartbeat, em nanossegundos do relógio do líder.
    public synchronized void medir(String id, long nanos) {
        Replica replica = replicas.get(id);
        if (replica != null) replica.latencia = nanos;
    }

    // Devolve a última latência medida e coloca réplicas ainda não medidas no fim.
    public synchronized long latencia(String id) {
        Replica replica = replicas.get(id);
        return replica == null ? Long.MAX_VALUE : replica.latencia;
    }

    // Reúne estado, quota, ocupação, reservas e último heartbeat para consulta fora do registo.
    public synchronized List<Vista> vistas() {
        List<Vista> lista = new ArrayList<>();
        for (Replica r : replicas.values()) {
            lista.add(new Vista(r.id, r.estado, r.usados, r.quota, r.reservados, r.monitor.ultimo()));
        }
        return lista;
    }
}
