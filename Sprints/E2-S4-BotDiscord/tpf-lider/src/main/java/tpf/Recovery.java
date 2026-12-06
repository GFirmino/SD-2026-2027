package tpf;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class Recovery {
    record Intervalo(long de, long ate) {
        // Formata um LSN isolado ou um intervalo inclusivo para a resposta Discord.
        @Override
        public String toString() { return de == ate ? Long.toString(de) : de + "–" + ate; }
    }

    record Resultado(List<Registo> registos, List<Intervalo> faltam, Set<String> usadas, List<String> integridade) { }
    record Obtencao(Sealed selado, List<Registo> registos, String origem, List<String> corrompidas) { }

    private final Path pasta;
    private final Catalog catalogo;
    private final ReplicaRegistry registo;
    private final PubSubHub hub;
    private final Pedidos pedidos;
    private final Manifestos manifestos;
    private final ChunkCrypto crypto;
    private final Desafios desafios;
    private final Eventos eventos;

    // Partilha a rede, a cifra do líder e as vistas do catálogo usadas no funcionamento normal.
    Recovery(Path pasta, Catalog catalogo, ReplicaRegistry registo, PubSubHub hub,
             Pedidos pedidos, Manifestos manifestos, ChunkCrypto crypto, Desafios desafios, Eventos eventos) {
        this.pasta = pasta;
        this.catalogo = catalogo;
        this.registo = registo;
        this.hub = hub;
        this.pedidos = pedidos;
        this.manifestos = manifestos;
        this.crypto = crypto;
        this.desafios = desafios;
        this.eventos = eventos;
    }

    // Devolve os registos do intervalo através do mesmo resultado usado na resposta Discord.
    List<Registo> recuperar(long de, long ate) throws IOException, InterruptedException {
        return recuperarIntervalo(de, ate).registos();
    }

    // DEFESA · Onde lê o líder um intervalo de LSN a partir das réplicas?
    // Só usa FETCH para ler os registos e calcula as lacunas que a resposta deve mostrar.
    Resultado recuperarIntervalo(long de, long ate) throws IOException, InterruptedException {
        if (de < 1 || de > ate) throw new IllegalArgumentException("Intervalo de LSN inválido");

        List<Registo> registos = new ArrayList<>();
        Set<String> usadas = new LinkedHashSet<>();
        List<String> integridade = new ArrayList<>();
        for (EntradaCatalogo entrada : catalogo.chunksEntre(de, ate)) {
            Obtencao obtido = pedirChunk(entrada, catalogo.copiasNaoMortas(entrada.chunkId(), registo), true);
            for (String id : obtido.corrompidas()) {
                integridade.add(entrada.chunkId() + " em " + id);
                invalidar(entrada.chunkId(), id);
            }
            if (obtido.selado() == null) continue;
            usadas.add(obtido.origem());
            obtido.registos().stream().filter(r -> r.lsn() >= de && r.lsn() <= ate).forEach(registos::add);
        }

        List<Intervalo> faltam = faltas(registos, de, ate);
        if (!faltam.isEmpty()) eventos.registar("ERRO", "LSN_EM_FALTA;" + faltam);
        return new Resultado(List.copyOf(registos), faltam, Set.copyOf(usadas), List.copyOf(integridade));
    }

    // DEFESA · Onde é verificado o hash antes de decifrar um DATA?
    // Ordena por latência medida e tenta outra réplica se houver silêncio ou integridade inválida.
    Obtencao pedirChunk(EntradaCatalogo entrada, Collection<String> candidatas, boolean abrir)
            throws InterruptedException {
        String chunkId = entrada.chunkId();
        List<String> corrompidas = new ArrayList<>();
        List<String> ordenadas = candidatas.stream().distinct().filter(hub::ligada)
                .sorted(Comparator.comparingLong(registo::latencia).thenComparing(Comparator.naturalOrder())).toList();

        for (String replica : ordenadas) {
            Pedidos.Resposta resposta = pedidos.pedir(Wire.DATA, replica, p -> new Wire.Fetch(p, chunkId).encode());
            if (resposta == null) continue;

            try {
                Wire.Bloco bloco = ((Wire.Data) resposta.valor()).bloco();
                byte[] bin = Mensagens.deB64(bloco.dados());
                if (!chunkId.equals(bloco.chunkId()) || bin.length != entrada.tamanho()
                        || !chunkId.equals(ChunkCrypto.hash(bin))) {
                    throw new GeneralSecurityException("Hash ou tamanho divergente");
                }
                Sealed selado = Manifestos.paraSelado(bloco);
                if (!abrir) return new Obtencao(selado, List.of(), replica, List.copyOf(corrompidas));
                List<Registo> registos = Chunk.read(crypto.open(selado));
                if (registos.get(0).lsn() != entrada.lsnDe() || registos.get(registos.size() - 1).lsn() != entrada.lsnAte()) {
                    throw new IOException("LSN divergente do catálogo");
                }
                return new Obtencao(selado, registos, replica, List.copyOf(corrompidas));
            } catch (GeneralSecurityException | IOException | IllegalArgumentException exception) {
                eventos.registar("INTEGRIDADE", chunkId + ";" + replica + ";" + exception.getMessage());
                corrompidas.add(replica);
            }
        }
        return new Obtencao(null, List.of(), null, List.copyOf(corrompidas));
    }

    // Retira uma cópia inválida e envia DELETE antes de permitir um novo STORE no mesmo destino.
    void invalidar(String chunkId, String id) throws IOException {
        synchronized (catalogo) {
            if (catalogo.removerReplica(chunkId, id)) {
                hub.publish(Wire.topicoReplica(id), new Wire.Delete(chunkId).encode());
            }
        }
    }

    // DEFESA · Onde se escolhe a versão mais alta do manifesto?
    // Autentica o conteúdo de cada resposta antes de comparar versões.
    private Manifestos.Conteudo escolherManifesto(List<Pedidos.Resposta> respostas) throws IOException {
        Manifestos.Conteudo primeira = null;
        Manifestos.Conteudo maior = null;
        for (Pedidos.Resposta resposta : respostas) {
            Wire.Manifesto manifesto = ((Wire.ManifestoResposta) resposta.valor()).manifesto();
            try {
                Manifestos.Conteudo candidato = manifestos.abrir(manifesto);
                if (primeira == null) primeira = candidato;
                if (maior == null || candidato.versao() > maior.versao()) maior = candidato;
                eventos.registar("MANIFESTO_VALIDO", candidato.versao() + ";" + resposta.replica());
            } catch (GeneralSecurityException | IllegalArgumentException exception) {
                eventos.registar("MANIFESTO_IGNORADO", manifesto.versao() + ";" + resposta.replica() + ";inválido");
            }
        }
        if (maior == null) throw new IOException("Nenhum manifesto autenticado foi recebido");
        manifestos.adiantar(maior.versao());
        Manifestos.Conteudo escolhido = Boolean.getBoolean("tpf.falha5") ? primeira : maior;
        for (Pedidos.Resposta resposta : respostas) {
            long versao = ((Wire.ManifestoResposta) resposta.valor()).manifesto().versao();
            if (versao < escolhido.versao()) eventos.registar("MANIFESTO_ANTIGO", versao + ";" + resposta.replica());
        }
        eventos.registar("MANIFESTO_ESCOLHIDO", Long.toString(escolhido.versao()));
        return escolhido;
    }

    // DEFESA · Onde é reconstruído o líder depois da perda do disco?
    // Recolhe manifestos e inventários antes de gravar o diário e publicar o catálogo refeito.
    void recuperarTudo() throws IOException, InterruptedException {
        var respostas = pedidos.difundir(Wire.MANIFESTO, p -> new Wire.PedidoManifesto(p).encode(),
                Wire.ESPERA_MANIFESTO_MS);
        Manifestos.Conteudo escolhido = escolherManifesto(respostas);

        Map<String, Set<String>> inventarios = new HashMap<>();
        var listas = pedidos.difundir(Mensagens.INVENTARIO, p -> new Wire.PedidoInventario(p).encode(), Wire.ACK_TIMEOUT_MS);
        for (Pedidos.Resposta resposta : listas) {
            Wire.Inventario inventario = (Wire.Inventario) resposta.valor();
            inventarios.put(resposta.replica(), Set.copyOf(inventario.chunkIds()));
        }

        Path selados = pasta.resolve("selados");
        List<EntradaCatalogo> reconstruido = new ArrayList<>();
        List<Registo> registos = new ArrayList<>();
        Map<String, List<String>> invalidos = new HashMap<>();
        for (EntradaCatalogo antiga : escolhido.entradas()) {
            if (antiga.estado() != EntradaCatalogo.Estado.DURAVEL) continue;
            Set<String> candidatas = new LinkedHashSet<>(antiga.replicas());
            for (Map.Entry<String, Set<String>> item : inventarios.entrySet()) {
                if (item.getValue().contains(antiga.chunkId())) candidatas.add(item.getKey());
                else if (candidatas.remove(item.getKey())) {
                    eventos.registar("INVENTARIO_AUSENTE", antiga.chunkId() + ";" + item.getKey());
                }
            }

            Obtencao obtido = pedirChunk(antiga, candidatas, true);
            if (obtido.selado() == null) throw new IOException("Nenhuma cópia válida de " + antiga.chunkId()
                    + " para os LSN " + antiga.lsnDe() + "–" + antiga.lsnAte());

            candidatas.removeAll(obtido.corrompidas());
            invalidos.put(antiga.chunkId(), obtido.corrompidas());
            guardarSelado(selados, obtido.selado());
            desafios.criar(antiga.chunkId(), obtido.selado().ciphertext());
            reconstruido.add(antiga.com(candidatas.stream().sorted().toList(), antiga.estado()));
            registos.addAll(obtido.registos());
        }

        StringBuilder diario = new StringBuilder();
        registos.forEach(registo -> diario.append(registo.toLine()).append('\n'));
        long de = registos.isEmpty() ? 0 : registos.get(0).lsn();
        long ate = registos.isEmpty() ? 0 : registos.get(registos.size() - 1).lsn();
        StringBuilder lacunas = new StringBuilder();
        for (Intervalo lacuna : faltas(registos, 1, ate)) {
            lacunas.append(lacuna.de()).append(';').append(lacuna.ate()).append('\n');
        }

        Ficheiros.escreverAtomico(pasta.resolve("lacunas.txt"), lacunas.toString());
        Ficheiros.escreverAtomico(pasta.resolve("registos.log"), diario.toString());
        catalogo.substituir(reconstruido);
        invalidos.forEach((chunk, ids) -> ids.forEach(id -> hub.publish(Wire.topicoReplica(id), new Wire.Delete(chunk).encode())));
        for (Map.Entry<String, Set<String>> inventario : inventarios.entrySet()) {
            for (String chunk : inventario.getValue()) {
                if (!catalogo.contem(chunk)) {
                    hub.publish(Wire.topicoReplica(inventario.getKey()), new Wire.Delete(chunk).encode());
                }
            }
        }
        eventos.registar("RECUPERADO", de + ";" + ate + ";" + registos.size());
    }

    // Reconstitui os pares locais para o LeaderStore conseguir validar a reabertura do diário.
    private static void guardarSelado(Path pasta, Sealed selado) throws IOException {
        String hdr = selado.keyVersion() + ";" + Mensagens.b64(selado.salt()) + ";" + Mensagens.b64(selado.nonce());
        Ficheiros.escreverAtomico(pasta.resolve(selado.id() + ".hdr"), hdr + "\n");
        Ficheiros.escreverAtomico(pasta.resolve(selado.id() + ".bin"), selado.ciphertext());
    }

    // Compara um intervalo inclusivo com a sequência de LSN recuperados sem percorrer LSN ausentes um a um.
    private static List<Intervalo> faltas(List<Registo> registos, long de, long ate) {
        List<Intervalo> faltam = new ArrayList<>();
        long seguinte = de;
        for (Registo registo : registos) {
            if (registo.lsn() > seguinte) faltam.add(new Intervalo(seguinte, registo.lsn() - 1));
            if (registo.lsn() == ate) return List.copyOf(faltam);
            seguinte = registo.lsn() + 1;
        }
        if (seguinte <= ate) faltam.add(new Intervalo(seguinte, ate));
        return List.copyOf(faltam);
    }
}
