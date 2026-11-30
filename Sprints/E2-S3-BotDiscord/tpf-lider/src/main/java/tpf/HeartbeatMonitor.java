package tpf;

/** Instante do último heartbeat de uma réplica e o estado que daí resulta. */
public class HeartbeatMonitor {
    private final long suspeitaMs;
    private final long mortaMs;
    private long ultimo;

    public HeartbeatMonitor(long agora) {
        this(agora, Wire.SUSPEITA_MS, Wire.MORTA_MS);
    }

    HeartbeatMonitor(long agora, long suspeitaMs, long mortaMs) {
        this.ultimo = agora;
        this.suspeitaMs = suspeitaMs;
        this.mortaMs = mortaMs;
    }

    public void registar(long agora) {
        ultimo = agora;
    }

    public long ultimo() {
        return ultimo;
    }

    // VIVA até SUSPEITA_MS sem heartbeats, SUSPEITA até MORTA_MS, depois MORTA.
    public ReplicaRegistry.EstadoReplica estado(long agora) {
        long silencio = agora - ultimo;
        if (silencio >= mortaMs) return ReplicaRegistry.EstadoReplica.MORTA;
        if (silencio >= suspeitaMs) return ReplicaRegistry.EstadoReplica.SUSPEITA;
        return ReplicaRegistry.EstadoReplica.VIVA;
    }
}
