package tpf;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;

/** Ligação WebSocket ao hub; não volta a ligar sozinha quando cai. */
public final class Ligacao {
    private final Consumer<String> aoReceber;
    private final Consumer<String> aoFechar;
    private final StringBuilder parcial = new StringBuilder();
    private volatile WebSocket ws;
    private volatile boolean fechada;
    private CompletableFuture<WebSocket> envioAnterior = CompletableFuture.completedFuture(null);

    // Guarda os callbacks para entregar mensagens completas e avisar quando o WebSocket termina.
    private Ligacao(Consumer<String> aoReceber, Consumer<String> aoFechar) {
        this.aoReceber = aoReceber;
        this.aoFechar = aoFechar;
    }

    // Bloqueia até a ligação estar aberta; lança exceção se o hub não responder.
    public static Ligacao abrir(URI url, Consumer<String> aoReceber, Consumer<String> aoFechar) {
        Ligacao ligacao = new Ligacao(aoReceber, aoFechar);
        ligacao.ws = HttpClient.newHttpClient().newWebSocketBuilder()
                .buildAsync(url, ligacao.new Ouvinte())
                .join();
        return ligacao;
    }

    // O WebSocket do JDK não aceita dois envios ao mesmo tempo, por isso ficam encadeados.
    public synchronized CompletableFuture<WebSocket> enviar(String mensagem) {
        if (fechada) return CompletableFuture.failedFuture(new IllegalStateException("Ligação fechada."));
        envioAnterior = envioAnterior
                .handle((ok, erro) -> null)
                .thenCompose(x -> ws.sendText(mensagem, true));
        envioAnterior.whenComplete((ok, erro) -> { if (erro != null) terminar("erro ao enviar: " + erro.getMessage()); });
        return envioAnterior;
    }

    // Indica se esta ligação ainda pode ser usada pelo serviço.
    public boolean aberta() {
        return !fechada;
    }

    // Pede um fecho normal do WebSocket e assinala o encerramento local.
    public void fechar() {
        WebSocket atual = ws;
        if (atual != null && !fechada) atual.sendClose(WebSocket.NORMAL_CLOSURE, "fim").exceptionally(e -> null);
        terminar("fechada localmente");
    }

    // Garante que aoFechar só é chamado uma vez, seja qual for a causa.
    private void terminar(String motivo) {
        synchronized (this) {
            if (fechada) return;
            fechada = true;
        }
        WebSocket atual = ws;
        if (atual != null) atual.abort();
        aoFechar.accept(motivo);
    }

    private final class Ouvinte implements WebSocket.Listener {
        // Pede ao WebSocket que comece a entregar dados ao ouvinte.
        @Override
        public void onOpen(WebSocket webSocket) {
            webSocket.request(1);
        }

        // Mensagens grandes (STORE) chegam em vários pedaços: só entrega quando last é true.
        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence dados, boolean last) {
            parcial.append(dados);
            if (last) {
                String mensagem = parcial.toString();
                parcial.setLength(0);
                try {
                    aoReceber.accept(mensagem);
                } catch (RuntimeException exception) {
                    System.err.println("Erro a tratar mensagem: " + exception);
                }
            }
            webSocket.request(1);
            return null;
        }

        // Ao receber o fecho do hub, encaminha o código e a razão para o tratamento comum.
        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int codigo, String razao) {
            terminar("fechada pelo hub (" + codigo + (razao == null || razao.isEmpty() ? "" : ": " + razao) + ")");
            return null;
        }

        // Ao receber um erro do WebSocket, termina a ligação e avisa o serviço.
        @Override
        public void onError(WebSocket webSocket, Throwable erro) {
            terminar("erro: " + erro.getMessage());
        }
    }
}
