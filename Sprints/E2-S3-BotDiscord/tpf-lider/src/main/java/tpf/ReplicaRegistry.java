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

        Replica(String id, long agora) {
            this.id = id;
            this.monitor = new HeartbeatMonitor(agora);
        }

        long livre() {
            return quota - usados - reservados;
        }
    }

    public record Vista(String id, EstadoReplica estado, long usados, long quota, long reservados, long ultimoHb) { }

    private final Map<String, Replica> replicas = new TreeMap<>();
    private final Eventos eventos;
    private final double alfa;

    public ReplicaRegistry(Eventos eventos) {
        this(eventos, Wire.ALFA);
    }

    ReplicaRegistry(Eventos eventos, double alfa) {
        this.eventos = eventos;
        this.alfa = alfa;
    }

    public synchronized void onHeartbeat(Mensagens.Heartbeat hb) {
        onHeartbeat(hb, System.currentTimeMillis());
    }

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

    public synchronized void atualizarEstados(long agora) {
        for (Replica replica : replicas.values()) mudarEstado(replica, replica.monitor.estado(agora));
    }

    private void mudarEstado(Replica replica, EstadoReplica novo) {
        if (replica.estado == novo) return;
        eventos.registar("ESTADO", replica.id + " " + replica.estado + " -> " + novo);
        replica.estado = novo;
    }

    // /replica-remover: deixa de contar para a colocação.
    public synchronized void remover(String id) {
        replicas.remove(id);
    }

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
        for (String id : escolhidas) replicas.get(id).reservados += tamanho;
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

    public synchronized List<Vista> vistas() {
        List<Vista> lista = new ArrayList<>();
        for (Replica r : replicas.values()) {
            lista.add(new Vista(r.id, r.estado, r.usados, r.quota, r.reservados, r.monitor.ultimo()));
        }
        return lista;
    }
}
