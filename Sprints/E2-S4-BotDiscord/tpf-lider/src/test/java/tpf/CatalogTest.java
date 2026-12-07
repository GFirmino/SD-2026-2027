package tpf;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class CatalogTest {
    @TempDir Path directory;

    // Verifica que o limiar combina a maioria de R com o mínimo absoluto.
    @Test
    void acksNecessariosSaoMinimoEMaioria() {
        assertEquals(2, Catalog.acksNecessarios(3, 2));
        assertEquals(3, Catalog.acksNecessarios(5, 2));
        assertEquals(2, Catalog.acksNecessarios(1, 2));
    }

    // Verifica que ACK repetidos não contam, que o estado DURAVEL persiste e que ainda pode faltar uma cópia.
    @Test
    void passaADuravelESobreviveAoReinicio() throws Exception {
        Path ficheiro = directory.resolve("catalogo.txt");
        String chunkId = "c".repeat(64);
        Catalog catalog = new Catalog(ficheiro, 3, 2);
        catalog.adicionar(chunkId, 1, 10, 4096);
        assertEquals(EntradaCatalogo.Estado.SELADO, catalog.confirmar(chunkId, "r1"));
        assertNull(catalog.confirmar(chunkId, "r1"));
        assertEquals(EntradaCatalogo.Estado.DURAVEL, catalog.confirmar(chunkId, "r2"));
        assertTrue(catalog.subreplicado(catalog.entradas().get(0)));

        Catalog reaberto = new Catalog(ficheiro, 3, 2);
        assertEquals(List.of("r1", "r2"), reaberto.copias(chunkId));
        assertEquals(chunkId + ";1;10;4096;r1,r2;DURAVEL", Files.readString(ficheiro).strip());
        assertFalse(Files.exists(directory.resolve("catalogo.txt.tmp")));
    }
}
