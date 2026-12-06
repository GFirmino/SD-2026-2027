package tpf;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.GeneralSecurityException;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

/** Caminho de escrita único do líder: WAL durável, chunk aberto e selagem. */
public final class LeaderStore implements AutoCloseable {
    private final Path directory;
    private final int maxBytes, padBytes;
    private final long sealingMs;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "selagem-chunk");
        thread.setDaemon(true);
        return thread;
    });
    private FileChannel journal, lockChannel;
    private FileLock lock;
    private ChunkCrypto crypto;
    private Chunk open = new Chunk();
    private ScheduledFuture<?> deadline;
    private long lastLsn;
    private IOException failure;
    private boolean closed;
    private final List<InfoSelado> selados = new ArrayList<>();
    private Consumer<InfoSelado> ouvinteSelagem;

    /** Dados de um chunk selado de que o caminho de escrita replicada precisa. */
    public record InfoSelado(String chunkId, long lsnDe, long lsnAte, long tamanho, Path pasta) { }

    // Abre a pasta do líder com os limites de tamanho, padding e selagem definidos em Wire.
    public LeaderStore(Path directory) throws IOException {
        this(directory, Wire.CHUNK_MAX_BYTES, Wire.PAD_BYTES, Wire.SELAGEM_MS);
    }

    // Obtém o bloqueio local, valida chave, diário e chunks existentes e repõe o que ainda não foi selado.
    LeaderStore(Path directory, int maxBytes, int padBytes, long sealingMs) throws IOException {
        if (maxBytes < 1 || padBytes < 1 || sealingMs < 1) throw new IllegalArgumentException("Limites inválidos.");
        this.directory = directory;
        this.maxBytes = maxBytes;
        this.padBytes = padBytes;
        this.sealingMs = sealingMs;
        try {
            Files.createDirectories(directory);
            lockChannel = FileChannel.open(directory.resolve("lider.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            try { lock = lockChannel.tryLock(); }
            catch (OverlappingFileLockException exception) { throw new IOException("Já existe um líder nesta pasta.", exception); }
            if (lock == null) throw new IOException("Já existe um líder nesta pasta.");
            journal = FileChannel.open(directory.resolve("registos.log"), StandardOpenOption.CREATE,
                    StandardOpenOption.READ, StandardOpenOption.WRITE);
            List<Registo> records = readJournal();
            Path sealedDirectory = directory.resolve("selados");
            Files.createDirectories(sealedDirectory);
            List<Path> binaries;
            try (var files = Files.list(sealedDirectory)) {
                binaries = files.filter(p -> p.getFileName().toString().endsWith(".bin")).sorted().toList();
            }
            Path keyPath = directory.resolve("master.key");
            if (!Files.exists(keyPath) && !binaries.isEmpty()) throw new IOException("Falta a master.key dos chunks existentes.");
            crypto = new ChunkCrypto(MasterKey.loadOrCreate(keyPath));
            Map<Long, Registo> porLsn = new HashMap<>();
            records.forEach(registo -> porLsn.put(registo.lsn(), registo));
            Set<Long> sealedLsns = new HashSet<>();
            for (Path binary : binaries) {
                String name = binary.getFileName().toString();
                String id = name.substring(0, name.length() - 4);
                Sealed loaded = Sealed.load(sealedDirectory, id);
                List<Registo> contents = Chunk.read(crypto.open(loaded));
                selados.add(new InfoSelado(id, contents.get(0).lsn(), contents.get(contents.size() - 1).lsn(),
                        loaded.size(), sealedDirectory));
                for (Registo record : contents) {
                    if (!record.equals(porLsn.get(record.lsn())) || !sealedLsns.add(record.lsn())) throw new IOException("Chunk divergente ou sobreposto ao registo durável.");
                }
            }
            Path ficheiroCatalogo = directory.resolve(Wire.FICHEIRO_CATALOGO);
            NavigableMap<Long, EntradaCatalogo> catalogadas = new TreeMap<>();
            if (Files.exists(ficheiroCatalogo)) {
                for (EntradaCatalogo entrada : Catalog.deManifesto(Files.readAllBytes(ficheiroCatalogo))) {
                    catalogadas.put(entrada.lsnDe(), entrada);
                }
            }
            // Repõe a cauda que ainda não entrou num chunk, mesmo quando uma cópia local foi removida.
            synchronized (this) {
                for (Registo record : records) {
                    Map.Entry<Long, EntradaCatalogo> entrada = catalogadas.floorEntry(record.lsn());
                    boolean jaCatalogado = entrada != null && record.lsn() <= entrada.getValue().lsnAte();
                    if (!sealedLsns.contains(record.lsn()) && !jaCatalogado) {
                        if (!open.isEmpty() && record.lsn() != open.lastLsn() + 1) sealOpen();
                        open.add(record);
                        if (open.size() >= maxBytes) sealOpen();
                    }
                }
                if (!open.isEmpty()) schedule(Math.max(0, sealingMs - (System.currentTimeMillis() - open.firstInstant())));
            }
        } catch (GeneralSecurityException | RuntimeException exception) {
            release();
            throw new IOException("Não foi possível abrir o armazenamento do líder.", exception);
        } catch (IOException exception) {
            release();
            throw exception;
        }
    }

    // Lê o diário local, descarta uma última linha incompleta e valida a sequência de LSN.
    private List<Registo> readJournal() throws IOException {
        // Um fim sem newline não chegou ao force/ack completo: não o tratar como registo válido.
        long length = journal.size();
        if (length > 0) {
            ByteBuffer one = ByteBuffer.allocate(1);
            long end = length;
            while (end > 0) {
                one.clear(); journal.read(one, end - 1);
                if (one.array()[0] == '\n') break;
                end--;
            }
            if (end != length) { journal.truncate(end); journal.force(true); }
        }
        List<Registo> records = new ArrayList<>();
        Map<Long, Long> lacunas = lerLacunas();
        long esperado = 1;
        try (BufferedReader reader = Files.newBufferedReader(directory.resolve("registos.log"), StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                Registo record;
                try { record = Registo.fromLine(line); }
                catch (IllegalArgumentException exception) { throw new IOException("Linha inválida em registos.log.", exception); }
                Long fimLacuna = lacunas.remove(esperado);
                if (fimLacuna != null) esperado = Math.addExact(fimLacuna, 1);
                if (record.lsn() != esperado) throw new IOException("LSN repetido ou em falta em registos.log.");
                records.add(record);
                esperado = Math.addExact(record.lsn(), 1);
            }
        }
        if (!lacunas.isEmpty()) throw new IOException("Lacunas incompatíveis com registos.log.");
        lastLsn = records.isEmpty() ? 0 : records.get(records.size() - 1).lsn();
        journal.position(journal.size());
        return records;
    }

    // Aceita apenas lacunas declaradas por uma recuperação total concluída.
    private Map<Long, Long> lerLacunas() throws IOException {
        Path ficheiro = directory.resolve("lacunas.txt");
        Map<Long, Long> lacunas = new LinkedHashMap<>();
        if (!Files.exists(ficheiro)) return lacunas;
        long anterior = 0;
        for (String linha : Files.readAllLines(ficheiro, StandardCharsets.UTF_8)) {
            String[] campos = linha.split(";", -1);
            if (campos.length != 2) throw new IOException("Formato de lacuna inválido.");
            long de = Long.parseLong(campos[0]);
            long ate = Long.parseLong(campos[1]);
            if (de <= anterior || ate < de) throw new IOException("Intervalos de lacunas inválidos.");
            lacunas.put(de, ate);
            anterior = ate;
        }
        return lacunas;
    }

    // DEFESA · Onde é atribuído o LSN?
    // Atribui um LSN, força a linha para o disco e alimenta o chunk aberto antes de devolver a confirmação.
    public synchronized long registar(String autor, String canal, String texto) throws IOException {
        ensureWritable();
        Registo record = new Registo(Math.addExact(lastLsn, 1), System.currentTimeMillis(), autor, canal, texto);
        record.binarySize();
        try {
            ByteBuffer line = ByteBuffer.wrap((record.toLine() + "\n").getBytes(StandardCharsets.UTF_8));
            while (line.hasRemaining()) journal.write(line);
            journal.force(true); // Nunca confirmar um LSN antes desta operação.
            lastLsn = record.lsn();
            event("REGISTO", "lsn=" + lastLsn);
            boolean first = open.isEmpty();
            open.add(record);
            if (open.size() >= maxBytes) sealOpen();
            else if (first) schedule(sealingMs);
            return lastLsn;
        } catch (IOException exception) {
            failure = exception;
            throw exception;
        }
    }

    // Marca o prazo de selagem do chunk atual e descarta a chamada se o chunk entretanto mudar.
    private void schedule(long delay) {
        Chunk expected = open;
        deadline = timer.schedule(() -> {
            synchronized (LeaderStore.this) {
                if (closed || failure != null || open != expected || open.isEmpty()) return;
                try { sealOpen(); }
                catch (IOException exception) {
                    failure = exception;
                    System.err.println("Falha na selagem: " + exception.getMessage());
                }
            }
        }, delay, TimeUnit.MILLISECONDS);
    }

    // DEFESA · Onde se sela um chunk?
    // Fecha, cifra e grava o chunk aberto antes de notificar a escrita replicada.
    private void sealOpen() throws IOException {
        if (open.isEmpty()) return;
        try {
            byte[] padded = open.seal(padBytes);
            Sealed sealed = crypto.seal(padded);
            sealed.save(directory.resolve("selados"));
            event("SELADO", "chunkId=" + sealed.id() + ";de=" + open.firstLsn() + ";ate=" + open.lastLsn()
                    + ";tamanho=" + sealed.size() + ";paddingBytes=" + padded.length);
            InfoSelado info = new InfoSelado(sealed.id(), open.firstLsn(), open.lastLsn(), sealed.size(),
                    directory.resolve("selados"));
            selados.add(info);
            if (ouvinteSelagem != null) ouvinteSelagem.accept(info);
            if (deadline != null) deadline.cancel(false);
            open = new Chunk();
        } catch (GeneralSecurityException exception) {
            throw new IOException("Falha a cifrar o chunk.", exception);
        }
    }

    // Regista quem trata os próximos chunks selados e devolve os que já existiam, sem falhas nem repetidos.
    public synchronized List<InfoSelado> aoSelar(Consumer<InfoSelado> ouvinte) {
        this.ouvinteSelagem = ouvinte;
        return List.copyOf(selados);
    }

    // Acrescenta ao log um evento de registo ou selagem com o instante da operação.
    private void event(String name, String details) throws IOException {
        Files.writeString(directory.resolve("eventos-lider.txt"), System.currentTimeMillis() + ";" + name + ";" + details + "\n",
                StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    // Impede novas escritas se o armazenamento tiver fechado ou registado uma falha de escrita ou selagem.
    private void ensureWritable() throws IOException {
        if (closed) throw new IOException("O armazenamento está fechado.");
        if (failure != null) throw new IOException("Armazenamento indisponível após uma falha de escrita/selagem.", failure);
    }

    // No fecho normal, sela o chunk que restar e liberta os recursos mesmo se a selagem falhar.
    @Override
    public synchronized void close() throws IOException {
        if (closed) return;
        try {
            if (failure == null) sealOpen();
        } finally {
            closed = true;
            release();
        }
    }

    // Para o temporizador e fecha o diário e o bloqueio local.
    private void release() {
        timer.shutdownNow();
        for (AutoCloseable resource : new AutoCloseable[] {journal, lock, lockChannel}) {
            if (resource != null) {
                try { resource.close(); }
                catch (Exception exception) { System.err.println("Falha a fechar o armazenamento: " + exception.getClass().getSimpleName()); }
            }
        }
    }
}
