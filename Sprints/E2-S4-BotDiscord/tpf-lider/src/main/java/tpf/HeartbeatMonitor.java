package tpf;

/** Instante do último heartbeat de uma réplica e o estado que daí resulta. */
public class HeartbeatMonitor {
    private final long suspeitaMs;
    private final long mortaMs;
    private long ultimo;

    // Inicia a monitorização com os prazos de suspeita e morte configurados em Wire.
    public HeartbeatMonitor(long agora) {
        this(agora, Wire.SUSPEITA_MS, Wire.MORTA_MS);
    }

    // Fixa os prazos de transição e o instante inicial de atividade.
    HeartbeatMonitor(long agora, long suspeitaMs, long mortaMs) {
        this.ultimo = agora;
        this.suspeitaMs = suspeitaMs;
        this.mortaMs = mortaMs;
    }

    // Atualiza o instante do heartbeat que serve de referência para os próximos prazos.
    public void registar(long agora) {
        ultimo = agora;
    }

    // Devolve o instante do último heartbeat para a vista do registo de réplicas.
    public long ultimo() {
        return ultimo;
    }

    // DEFESA · Onde se deteta uma réplica suspeita ou morta?
    // VIVA até SUSPEITA_MS sem heartbeats, SUSPEITA até MORTA_MS, depois MORTA.
    public ReplicaRegistry.EstadoReplica estado(long agora) {
        long silencio = agora - ultimo;
        if (silencio >= mortaMs) return ReplicaRegistry.EstadoReplica.MORTA;
        if (silencio >= suspeitaMs) return ReplicaRegistry.EstadoReplica.SUSPEITA;
        return ReplicaRegistry.EstadoReplica.VIVA;
    }
}
