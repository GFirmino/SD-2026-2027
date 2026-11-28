package tpf;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** Catálogo do líder: onde está cada chunk e se já é durável. Reescrito atomicamente a cada alteração. */
public class Catalog {
    private final Path ficheiro;
    private final int r;
    private final int wMin;
    private final Map<String, EntradaCatalogo> entradas = new LinkedHashMap<>();

    public Catalog(Path ficheiro) throws IOException {
        this(ficheiro, Wire.R, Wire.W_MIN);
    }

    Catalog(Path ficheiro, int r, int wMin) throws IOException {
        this.ficheiro = ficheiro;
        this.r = r;
        this.wMin = wMin;
        if (Files.exists(ficheiro)) {
            for (String linha : Files.readAllLines(ficheiro, StandardCharsets.UTF_8)) {
                if (linha.isBlank()) continue;
                EntradaCatalogo entrada = EntradaCatalogo.fromLinha(linha);
                entradas.put(entrada.chunkId(), entrada);
            }
        }
    }

    // ACK necessários para DURAVEL: o mínimo absoluto e a maioria de R.
    public static int acksNecessarios(int r, int wMin) {
        return Math.max(wMin, r / 2 + 1);
    }

    public int acksNecessarios() {
        return acksNecessarios(r, wMin);
    }

    public int r() {
        return r;
    }

    public synchronized boolean contem(String chunkId) {
        return entradas.containsKey(chunkId);
    }

    public synchronized void adicionar(String chunkId, long lsnDe, long lsnAte, long tamanho) throws IOException {
        if (entradas.containsKey(chunkId)) return;
        entradas.put(chunkId, new EntradaCatalogo(chunkId, lsnDe, lsnAte, tamanho, List.of(), EntradaCatalogo.Estado.SELADO));
        gravarAtomico();
    }

    // Acrescenta uma cópia confirmada. Devolve o estado resultante, ou null se a cópia já estava registada.
    public synchronized EntradaCatalogo.Estado confirmar(String chunkId, String replica) throws IOException {
        EntradaCatalogo entrada = entradas.get(chunkId);
        if (entrada == null) throw new IllegalArgumentException("chunk desconhecido: " + chunkId);
        if (entrada.replicas().contains(replica)) return null;
        List<String> copias = new ArrayList<>(entrada.replicas());
        copias.add(replica);
        EntradaCatalogo.Estado estado = copias.size() >= acksNecessarios()
                ? EntradaCatalogo.Estado.DURAVEL : EntradaCatalogo.Estado.SELADO;
        entradas.put(chunkId, entrada.com(copias, estado));
        gravarAtomico();
        return estado;
    }

    public synchronized List<String> copias(String chunkId) {
        EntradaCatalogo entrada = entradas.get(chunkId);
        return entrada == null ? List.of() : entrada.replicas();
    }

    public synchronized List<EntradaCatalogo> entradas() {
        return List.copyOf(entradas.values());
    }

    // Subreplicado não é um estado: é derivado do número de cópias.
    public boolean subreplicado(EntradaCatalogo entrada) {
        return entrada.replicas().size() < r;
    }

    synchronized void gravarAtomico() throws IOException {
        StringBuilder texto = new StringBuilder();
        for (EntradaCatalogo entrada : entradas.values()) texto.append(entrada.toLinha()).append('\n');
        Ficheiros.escreverAtomico(ficheiro, texto.toString());
    }
}
