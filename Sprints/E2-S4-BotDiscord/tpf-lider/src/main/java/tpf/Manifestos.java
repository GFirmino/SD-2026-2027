package tpf;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.List;

final class Manifestos {
    private static final String FORMATO = "TPF-MANIFESTO-1;";

    record Conteudo(long versao, List<EntradaCatalogo> entradas) { }

    private final Catalog catalogo;
    private final ChunkCrypto crypto;
    private final PubSubHub hub;
    private final ReplicaRegistry registo;
    private final Eventos eventos;
    private final Path ficheiroVersao;
    private long versao;
    private long ultimaRevisao = -1;
    private long ultimaPublicacao;
    private volatile Wire.Manifesto ultimo;

    // Carrega a versão persistida para a sequência continuar depois do reinício.
    Manifestos(Path pasta, Catalog catalogo, ChunkCrypto crypto, PubSubHub hub,
               ReplicaRegistry registo, Eventos eventos) throws IOException {
        this.catalogo = catalogo;
        this.crypto = crypto;
        this.hub = hub;
        this.registo = registo;
        this.eventos = eventos;
        this.ficheiroVersao = pasta.resolve("manifesto-versao.txt");
        if (Files.exists(ficheiroVersao)) {
            try {
                versao = Long.parseLong(Files.readString(ficheiroVersao).strip());
                if (versao < 0) throw new NumberFormatException();
            } catch (NumberFormatException exception) {
                throw new IOException("Versão persistida do manifesto inválida", exception);
            }
        }
    }

    // Conserva a versão mais alta autenticada encontrada durante a recuperação.
    synchronized void adiantar(long recuperada) throws IOException {
        if (recuperada <= versao) return;
        Ficheiros.escreverAtomico(ficheiroVersao, Long.toString(recuperada) + "\n");
        versao = recuperada;
    }

    // Devolve a última versão atribuída pelo líder.
    synchronized long versao() { return versao; }

    // DEFESA · Onde é publicado o manifesto?
    // Trata alterações do catálogo e publicações periódicas com a mesma sequência de versões.
    synchronized void publicar() {
        long agora = System.currentTimeMillis();
        long revisao;
        byte[] catalogoSerializado;
        synchronized (catalogo) {
            revisao = catalogo.revisao();
            if (revisao == ultimaRevisao && agora - ultimaPublicacao < Wire.MANIFESTO_MS) return;
            catalogoSerializado = catalogo.paraManifesto();
        }
        try {
            long nova = Math.addExact(versao, 1);
            byte[] prefixo = (FORMATO + nova + "\n").getBytes(StandardCharsets.UTF_8);
            byte[] dados = Arrays.copyOf(prefixo, prefixo.length + catalogoSerializado.length);
            System.arraycopy(catalogoSerializado, 0, dados, prefixo.length, catalogoSerializado.length);
            Wire.Manifesto envelope = new Wire.Manifesto(nova, deSelado(crypto.selarManifesto(dados)));
            adiantar(nova);
            ultimo = envelope;
            ultimaPublicacao = agora;
            ultimaRevisao = revisao;
            String mensagem = envelope.encode();
            for (ReplicaRegistry.Vista vista : registo.vistas()) {
                if (vista.estado() == ReplicaRegistry.EstadoReplica.VIVA) {
                    hub.publish(Wire.topicoReplica(vista.id()), mensagem);
                }
            }
            eventos.registar("MANIFESTO", Long.toString(nova));
        } catch (GeneralSecurityException | IOException | ArithmeticException exception) {
            eventos.registar("ERRO", "manifesto;" + exception.getMessage());
        }
    }

    // Reenvia a imagem atual quando o heartbeat anuncia que a réplica ainda não a tem.
    void atualizarReplica(String id, long guardada) {
        Wire.Manifesto manifesto = ultimo;
        if (manifesto != null && guardada < manifesto.versao()) {
            hub.publish(Wire.topicoReplica(id), manifesto.encode());
        }
    }

    // DEFESA · Onde se autentica a versão do manifesto?
    // Abre o envelope com hash e tag GCM e compara a versão exterior com a versão cifrada.
    Conteudo abrir(Wire.Manifesto manifesto) throws GeneralSecurityException {
        byte[] texto = crypto.open(paraSelado(manifesto.bloco()));
        byte[] prefixo = (FORMATO + manifesto.versao() + "\n").getBytes(StandardCharsets.UTF_8);
        if (manifesto.versao() < 1 || texto.length < prefixo.length
                || !Arrays.equals(prefixo, Arrays.copyOf(texto, prefixo.length))) {
            throw new GeneralSecurityException("Versão de manifesto não autenticada");
        }
        return new Conteudo(manifesto.versao(),
                Catalog.deManifesto(Arrays.copyOfRange(texto, prefixo.length, texto.length)));
    }

    // Prepara um envelope de transporte com os três arrays em Base64.
    static Wire.Bloco deSelado(Sealed selado) {
        return new Wire.Bloco(selado.id(), selado.keyVersion(), Mensagens.b64(selado.salt()),
                Mensagens.b64(selado.nonce()), Mensagens.b64(selado.ciphertext()));
    }

    // Reconstrói o objeto que ChunkCrypto pode verificar e abrir.
    static Sealed paraSelado(Wire.Bloco bloco) {
        return new Sealed(bloco.chunkId(), bloco.versaoChave(), Mensagens.deB64(bloco.salt()),
                Mensagens.deB64(bloco.nonce()), Mensagens.deB64(bloco.dados()));
    }
}
