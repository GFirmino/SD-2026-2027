package tpf;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** Catálogo do líder: onde está cada chunk e se já é durável. Reescrito atomicamente a cada alteração. */
public class Catalog {
    private final Path ficheiro;
    private volatile int r;
    private long revisao;
    private final int wMin;
    private final Map<String, EntradaCatalogo> entradas = new LinkedHashMap<>();

    // Abre o catálogo com o fator de replicação e o mínimo de ACK definidos em Wire.
    public Catalog(Path ficheiro) throws IOException {
        this(ficheiro, Wire.R, Wire.W_MIN);
    }

    // Carrega as entradas persistidas, se existirem, e fixa os limiares desta instância.
    Catalog(Path ficheiro, int r, int wMin) throws IOException {
        this.ficheiro = ficheiro;
        this.r = r;
        this.wMin = wMin;
        if (Files.exists(ficheiro)) {
            for (EntradaCatalogo entrada : deManifesto(Files.readAllBytes(ficheiro))) {
                entradas.put(entrada.chunkId(), entrada);
            }
        }
    }

    // ACK necessários para DURAVEL: o mínimo absoluto e a maioria de R.
    public static int acksNecessarios(int r, int wMin) {
        return Math.max(wMin, r / 2 + 1);
    }

    // Calcula quantos ACK tornam um chunk DURAVEL nesta instância do catálogo.
    public int acksNecessarios() {
        return acksNecessarios(r, wMin);
    }

    // Devolve o número de cópias que a escrita replicada procura manter por chunk.
    public int r() {
        return r;
    }

    // Verifica se o identificador já tem uma entrada no catálogo local.
    public synchronized boolean contem(String chunkId) {
        return entradas.containsKey(chunkId);
    }

    // Persiste a entrada SELADO com o intervalo de LSN e sem cópias confirmadas. Uma entrada existente é preservada.
    public synchronized void adicionar(String chunkId, long lsnDe, long lsnAte, long tamanho) throws IOException {
        if (entradas.containsKey(chunkId)) return;
        atualizar(new EntradaCatalogo(chunkId, lsnDe, lsnAte, tamanho, List.of(), EntradaCatalogo.Estado.SELADO));
    }

    // DEFESA · Onde passa um chunk a DURAVEL?
    // Acrescenta uma cópia confirmada. Devolve o estado resultante, ou null se a cópia já estava registada.
    public synchronized EntradaCatalogo.Estado confirmar(String chunkId, String replica) throws IOException {
        EntradaCatalogo entrada = entradas.get(chunkId);
        if (entrada == null) throw new IllegalArgumentException("chunk desconhecido: " + chunkId);
        if (entrada.replicas().contains(replica)) return null;
        List<String> copias = new ArrayList<>(entrada.replicas());
        copias.add(replica);
        EntradaCatalogo.Estado estado = entrada.estado() == EntradaCatalogo.Estado.DURAVEL
                || copias.size() >= acksNecessarios() ? EntradaCatalogo.Estado.DURAVEL : EntradaCatalogo.Estado.SELADO;
        atualizar(entrada.com(copias, estado));
        return estado;
    }

    // Consulta uma entrada imutável pelo identificador do chunk.
    public synchronized EntradaCatalogo entrada(String id) { return entradas.get(id); }

    // Devolve os IDs das réplicas com cópia confirmada. Um chunk desconhecido devolve uma lista vazia.
    public synchronized List<String> copias(String chunkId) {
        EntradaCatalogo entrada = entradas.get(chunkId);
        return entrada == null ? List.of() : entrada.replicas();
    }

    // Devolve uma fotografia imutável das entradas pela ordem de inserção.
    public synchronized List<EntradaCatalogo> entradas() {
        return List.copyOf(entradas.values());
    }

    // Subreplicado não é um estado: é derivado do número de cópias.
    public boolean subreplicado(EntradaCatalogo entrada) {
        return entrada.replicas().size() < r;
    }

    // DEFESA · Onde é guardado o catálogo?
    // Serializa todas as entradas e substitui o ficheiro do catálogo atomicamente sob o mesmo monitor.
    synchronized void gravarAtomico() throws IOException {
        Ficheiros.escreverAtomico(ficheiro, serializar(entradas.values()));
    }
    // DEFESA · Onde se altera R durante a execução?
    // As rondas seguintes leem este valor sem reiniciar o líder.
    public synchronized void configurarR(int novoR) {
        if (novoR < 1) throw new IllegalArgumentException("R deve ser positivo");
        r = novoR;
    }

    // Publica o catálogo inteiro em UTF-8 no mesmo formato de catalogo.txt.
    public synchronized byte[] paraManifesto() {
        return serializar(entradas.values()).getBytes(StandardCharsets.UTF_8);
    }

    // Reconstrói as entradas de um manifesto autenticado e valida IDs e intervalos.
    public static List<EntradaCatalogo> deManifesto(byte[] dados) {
        List<EntradaCatalogo> lista = new String(dados, StandardCharsets.UTF_8).lines()
                .filter(linha -> !linha.isBlank())
                .map(EntradaCatalogo::fromLinha)
                .sorted(Comparator.comparingLong(EntradaCatalogo::lsnDe))
                .toList();
        Set<String> ids = new HashSet<>();
        long anterior = 0;
        for (EntradaCatalogo entrada : lista) {
            if (!ids.add(entrada.chunkId()) || entrada.lsnDe() <= anterior
                    || new HashSet<>(entrada.replicas()).size() != entrada.replicas().size()
                    || entrada.replicas().stream().anyMatch(id -> !id.matches("[A-Za-z0-9_-]{1,32}"))) {
                throw new IllegalArgumentException("Catálogo contém IDs, réplicas ou LSN inválidos");
            }
            anterior = entrada.lsnAte();
        }
        return lista;
    }

    // Versão da imagem local usada para detetar alterações desde o último manifesto.
    public synchronized long revisao() { return revisao; }

    // Regista a existência de uma cópia conhecida por inventário.
    public synchronized EntradaCatalogo.Estado adicionarReplica(String chunkId, String replica) throws IOException {
        return entradas.containsKey(chunkId) ? confirmar(chunkId, replica) : null;
    }

    // Retira uma cópia sem apagar a entrada nem revogar a durabilidade já alcançada.
    public synchronized boolean removerReplica(String chunkId, String replica) throws IOException {
        EntradaCatalogo entrada = entradas.get(chunkId);
        if (entrada == null || !entrada.replicas().contains(replica)) return false;
        List<String> copias = new ArrayList<>(entrada.replicas());
        copias.remove(replica);
        atualizar(entrada.com(copias, entrada.estado()));
        return true;
    }

    // Seleciona os chunks que intersectam o intervalo inclusivo.
    public synchronized List<EntradaCatalogo> chunksEntre(long lsnDe, long lsnAte) {
        return entradas.values().stream().filter(e -> e.lsnAte() >= lsnDe && e.lsnDe() <= lsnAte)
                .sorted(Comparator.comparingLong(EntradaCatalogo::lsnDe)).toList();
    }

    // Conta as cópias em VIVA e SUSPEITA através de uma vista do registo.
    public List<String> copiasNaoMortas(String chunkId, ReplicaRegistry registry) {
        Set<String> ids = new HashSet<>();
        for (ReplicaRegistry.Vista vista : registry.vistas()) {
            if (vista.estado() != ReplicaRegistry.EstadoReplica.MORTA) ids.add(vista.id());
        }
        return copias(chunkId).stream().filter(ids::contains).toList();
    }

    // Substitui todo o catálogo depois de a recuperação ter validado os ficheiros.
    public synchronized void substituir(List<EntradaCatalogo> lista) throws IOException {
        Map<String, EntradaCatalogo> nova = new LinkedHashMap<>();
        lista.forEach(e -> nova.put(e.chunkId(), e));
        Ficheiros.escreverAtomico(ficheiro, serializar(nova.values()));
        entradas.clear();
        entradas.putAll(nova);
        revisao++;
    }

    // Persiste a alteração antes de a tornar visível a outros leitores.
    private void atualizar(EntradaCatalogo entrada) throws IOException {
        Map<String, EntradaCatalogo> nova = new LinkedHashMap<>(entradas);
        nova.put(entrada.chunkId(), entrada);
        Ficheiros.escreverAtomico(ficheiro, serializar(nova.values()));
        entradas.put(entrada.chunkId(), entrada);
        revisao++;
    }

    // Converte uma coleção ordenada no formato persistente do catálogo.
    private static String serializar(Collection<EntradaCatalogo> lista) {
        StringBuilder texto = new StringBuilder();
        for (EntradaCatalogo entrada : lista) texto.append(entrada.toLinha()).append('\n');
        return texto.toString();
    }

}
