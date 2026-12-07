package tpf;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class Sprint4Test {
    @TempDir Path pasta;

    // Verifica que a versão exterior não pode promover um manifesto antigo autenticado.
    @Test
    void manifestoAdulteradoNaVersaoFalha() throws Exception {
        Eventos eventos = new Eventos(pasta.resolve("eventos-lider.txt"));
        Catalog catalogo = new Catalog(pasta.resolve("catalogo.txt"));
        ChunkCrypto cifra = new ChunkCrypto(new byte[32]);
        PubSubHub hub = new PubSubHub(0, pasta.resolve("replicas.txt"), eventos);
        Manifestos manifestos = new Manifestos(pasta, catalogo, cifra, hub, new ReplicaRegistry(eventos), eventos);
        Sealed selado = cifra.selarManifesto("TPF-MANIFESTO-1;7\n".getBytes(StandardCharsets.UTF_8));
        Wire.Bloco bloco = Manifestos.deSelado(selado);

        assertEquals(7, manifestos.abrir(new Wire.Manifesto(7, bloco)).versao());
        assertThrows(GeneralSecurityException.class, () -> manifestos.abrir(new Wire.Manifesto(8, bloco)));
        byte[] errado = selado.ciphertext();
        errado[0] ^= 1;
        Wire.Bloco adulterado = new Wire.Bloco(bloco.chunkId(), bloco.versaoChave(), bloco.salt(), bloco.nonce(),
                Mensagens.b64(errado));
        assertThrows(GeneralSecurityException.class, () -> manifestos.abrir(new Wire.Manifesto(7, adulterado)));
    }

    // Exercita a persistência de desafios consumidos e a contagem prevista na ficha.
    @Test
    void desafiosNaoSaoReutilizadosAoReiniciar() throws Exception {
        String id = "a".repeat(64);
        Desafios desafios = new Desafios(pasta);
        desafios.criar(id, new byte[4096]);
        HashSet<String> usados = new HashSet<>();

        for (int i = 0; i < Wire.DESAFIOS_POR_CHUNK; i++) {
            Desafios.Desafio desafio = new Desafios(pasta).consumir(id);
            assertNotNull(desafio);
            assertEquals(1024, desafio.comprimento());
            assertTrue(usados.add(desafio.nonce()));
        }
        assertNull(new Desafios(pasta).consumir(id));
    }

    // Verifica que um estado durável não é revogado quando só uma cópia permanece.
    @Test
    void catalogoSerializaEConservaDurabilidade() throws Exception {
        Catalog catalogo = new Catalog(pasta.resolve("catalogo.txt"), 3, 2);
        String id = "b".repeat(64);
        catalogo.adicionar(id, 1, 10, 1024);
        catalogo.confirmar(id, "A");
        catalogo.confirmar(id, "B");
        catalogo.removerReplica(id, "B");
        assertEquals(catalogo.entradas(), Catalog.deManifesto(catalogo.paraManifesto()));
        assertEquals(List.of("A"), catalogo.copias(id));
        assertEquals(EntradaCatalogo.Estado.DURAVEL, catalogo.entrada(id).estado());
    }

    // Demonstra que o ID de texto em claro não identifica o binário transmitido.
    @Test
    void falha2TrocaHashEImpedeAbrir() throws Exception {
        ChunkCrypto crypto = new ChunkCrypto(new byte[32]);
        byte[] texto = {1, 2, 3};
        System.setProperty("tpf.falha2", "true");
        try {
            Sealed selado = crypto.seal(texto);
            assertEquals(ChunkCrypto.hash(texto), selado.id());
            assertNotEquals(ChunkCrypto.hash(selado.ciphertext()), selado.id());
            assertThrows(GeneralSecurityException.class, () -> crypto.open(selado));
        } finally {
            System.clearProperty("tpf.falha2");
        }
    }

    // Demonstra o nonce fixo da falha 6 e verifica que o salt continua a variar.
    @Test
    void falha6RepeteNonceMasMantemSaltNovo() throws Exception {
        ChunkCrypto crypto = new ChunkCrypto(new byte[32]);
        System.setProperty("tpf.falha6", "true");
        try {
            Sealed primeiro = crypto.seal(new byte[] {1, 2, 3});
            Sealed segundo = crypto.seal(new byte[] {1, 2, 3});
            assertArrayEquals(new byte[12], primeiro.nonce());
            assertArrayEquals(primeiro.nonce(), segundo.nonce());
            assertFalse(Arrays.equals(primeiro.salt(), segundo.salt()));
            assertNotEquals(primeiro.id(), segundo.id());
        } finally {
            System.clearProperty("tpf.falha6");
        }
    }

    // Verifica a correlação dos envelopes e um inventário sem conteúdo.
    @Test
    void respostasMantemPedidoEIdentidade() {
        var bloco = new Wire.Bloco("a".repeat(64), 1, "c2FsdA==", "bm9uY2U=", "Ymlu");
        var resposta = new Wire.ManifestoResposta("A", "ped123", new Wire.Manifesto(7, bloco));
        assertEquals(resposta, Wire.ManifestoResposta.decode(resposta.encode()));
        var inventario = new Wire.Inventario("B", "-", List.of());
        assertEquals(inventario, Wire.Inventario.decode(inventario.encode()));
        assertThrows(IllegalArgumentException.class, () -> Wire.Inventario.decode("INVENTARIO;A;1;2;"));
    }
}
