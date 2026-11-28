package tpf;

public final class Wire {
    public static final long PERIODO_HB_MS = Long.getLong("tpf.periodoHbMs", 2000);
    public static final long BACKOFF_MIN_MS = Long.getLong("tpf.backoffMinMs", 1000);
    public static final long BACKOFF_MAX_MS = Long.getLong("tpf.backoffMaxMs", 30000);

    public static final String TOPICO_LIDER = "tpf-lider";
    public static final String TOPICO_CTL = "tpf-ctl";
    public static final String PREFIXO_TOPICO_REPLICA = "tpf-r-";

    static {
        if (PERIODO_HB_MS < 1 || BACKOFF_MIN_MS < 1 || BACKOFF_MAX_MS < BACKOFF_MIN_MS) {
            throw new IllegalArgumentException("PERIODO_HB_MS ou limites de backoff inválidos.");
        }
    }

    public static String topicoReplica(String id) {
        return PREFIXO_TOPICO_REPLICA + id;
    }

    private Wire() { }
}
