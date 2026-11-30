package tpf;

import java.nio.file.Path;

public final class Wire {
    public static final int CHUNK_MAX_BYTES = Integer.getInteger("tpf.chunkMaxBytes", 65536);
    public static final int PAD_BYTES = Integer.getInteger("tpf.padBytes", 4096);
    public static final long SELAGEM_MS = Long.getLong("tpf.selagemMs", 5000);
    public static final Path DATA_DIR = Path.of(System.getProperty("tpf.dataDir", "dados-lider"));

    // Hub, réplicas e escrita replicada.
    public static final int PORTO = Integer.getInteger("tpf.porto", 8765);
    public static final long PERIODO_HB_MS = Long.getLong("tpf.periodoHbMs", 2000);
    public static final long SUSPEITA_MS = Long.getLong("tpf.suspeitaMs", 6000);
    public static final long MORTA_MS = Long.getLong("tpf.mortaMs", 10000);
    public static final long TOKEN_VALIDADE_MS = Long.getLong("tpf.tokenValidadeMs", 600000);
    public static final int R = Integer.getInteger("tpf.r", 3);
    public static final int W_MIN = Integer.getInteger("tpf.wMin", 2);
    public static final long ACK_TIMEOUT_MS = Long.getLong("tpf.ackTimeoutMs", 4000);
    public static final int MAX_RONDAS = Integer.getInteger("tpf.maxRondas", 3);
    public static final long MARGEM_BYTES = Long.getLong("tpf.margemBytes", 65536);
    public static final double ALFA = Double.parseDouble(System.getProperty("tpf.alfa", "1.0"));
    public static final long BACKOFF_MIN_MS = Long.getLong("tpf.backoffMinMs", 1000);
    public static final long BACKOFF_MAX_MS = Long.getLong("tpf.backoffMaxMs", 30000);

    public static final String TOPICO_LIDER = "tpf-lider";
    public static final String TOPICO_CTL = "tpf-ctl";
    public static final String PREFIXO_TOPICO_REPLICA = "tpf-r-";

    public static final String FICHEIRO_REPLICAS = "replicas.txt";
    public static final String FICHEIRO_CATALOGO = "catalogo.txt";

    static {
        if (CHUNK_MAX_BYTES < 1 || PAD_BYTES < 1 || SELAGEM_MS < 1) {
            throw new IllegalArgumentException("Os limites de chunk, padding e selagem devem ser positivos.");
        }
        if (PORTO < 1 || PORTO > 65535) throw new IllegalArgumentException("tpf.porto inválido.");
        if (PERIODO_HB_MS < 1 || SUSPEITA_MS <= PERIODO_HB_MS || MORTA_MS <= SUSPEITA_MS) {
            throw new IllegalArgumentException("É preciso PERIODO_HB_MS < SUSPEITA_MS < MORTA_MS.");
        }
        if (R < 1 || W_MIN < 1 || ACK_TIMEOUT_MS < 1 || MAX_RONDAS < 1 || TOKEN_VALIDADE_MS < 1) {
            throw new IllegalArgumentException("R, W_MIN, ACK_TIMEOUT_MS, MAX_RONDAS e TOKEN_VALIDADE_MS devem ser positivos.");
        }
        if (MARGEM_BYTES < 0 || ALFA < 0 || BACKOFF_MIN_MS < 1 || BACKOFF_MAX_MS < BACKOFF_MIN_MS) {
            throw new IllegalArgumentException("MARGEM_BYTES, ALFA ou limites de backoff inválidos.");
        }
    }

    public static String topicoReplica(String id) {
        return PREFIXO_TOPICO_REPLICA + id;
    }

    private Wire() { }
}
