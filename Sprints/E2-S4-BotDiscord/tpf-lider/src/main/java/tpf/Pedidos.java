package tpf;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

final class Pedidos {
    record Resposta(String replica, Object valor) { }
    private record Janela(String tipo, String alvo, BlockingQueue<Resposta> fila) { }

    private final PubSubHub hub;
    private final Map<String, Janela> pendentes = new ConcurrentHashMap<>();

    // Envia através do hub que mantém as sessões autenticadas.
    Pedidos(PubSubHub hub) {
        this.hub = hub;
    }

    // DEFESA · Onde são ignoradas as respostas fora do pedido?
    // Só entrega respostas com pedido ativo, tipo certo e identidade esperada.
    boolean receber(String tipo, String replica, String id, Object valor) {
        Janela janela = pendentes.get(id);
        if (janela == null || !janela.tipo().equals(tipo)) return false;
        if (janela.alvo() != null && !janela.alvo().equals(replica)) return false;
        return janela.fila().offer(new Resposta(replica, valor));
    }

    // Envia um pedido dirigido, espera pelo prazo e remove a correlação mesmo em caso de interrupção.
    Resposta pedir(String tipo, String replica, Function<String, String> mensagem) throws InterruptedException {
        String id = UUID.randomUUID().toString();
        Janela janela = new Janela(tipo, replica, new LinkedBlockingQueue<>(1));
        pendentes.put(id, janela);
        try {
            if (hub.publish(Wire.topicoReplica(replica), mensagem.apply(id)) == 0) return null;
            return janela.fila().poll(Wire.ACK_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } finally {
            pendentes.remove(id);
        }
    }

    // Repete a difusão para incluir réplicas que subscrevem durante a janela.
    List<Resposta> difundir(String tipo, Function<String, String> mensagem, long millis) throws InterruptedException {
        String id = UUID.randomUUID().toString();
        Janela janela = new Janela(tipo, null, new LinkedBlockingQueue<>(2048));
        pendentes.put(id, janela);
        List<Resposta> respostas = new ArrayList<>();
        Set<String> recebidas = new HashSet<>();
        long fim = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        long reenviar = 0;
        try {
            String texto = mensagem.apply(id);
            while (System.nanoTime() < fim) {
                long agora = System.nanoTime();
                if (reenviar == 0 || agora >= reenviar) {
                    hub.publish(Wire.TOPICO_CTL, texto);
                    reenviar = agora + TimeUnit.MILLISECONDS.toNanos(250);
                }
                Resposta resposta = janela.fila().poll(Math.max(0, Math.min(fim, reenviar) - agora),
                        TimeUnit.NANOSECONDS);
                if (resposta != null && recebidas.add(resposta.replica())) respostas.add(resposta);
            }
            return List.copyOf(respostas);
        } finally {
            pendentes.remove(id);
        }
    }
}
