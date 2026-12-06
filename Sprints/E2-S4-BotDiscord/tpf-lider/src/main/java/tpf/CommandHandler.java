package tpf;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.*;
import net.dv8tion.jda.api.interactions.InteractionHook;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.interactions.commands.OptionMapping;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;
import net.dv8tion.jda.api.interactions.commands.build.SlashCommandData;
import net.dv8tion.jda.api.utils.FileUpload;

public class CommandHandler implements AutoCloseable {

    private static final String ADMIN_ROLE_NAME = "admin-arquivo";
    private static final Set<String> ADMIN_COMMANDS = Set.of(
            "config", "replica-token", "replica-remover", "rajada", "comandos-admin"
    );
    private static final Set<String> HELP_COMMANDS = Set.of("comandos-lider", "comandos-admin");

    private final long guildId;
    private final LeaderStore store;
    private final ExecutorService writes;
    private final ExecutorService bursts = Executors.newSingleThreadExecutor();
    private final ExecutorService leituras = Executors.newSingleThreadExecutor();
    private final PubSubHub hub;
    private final ReplicaRegistry registry;
    private final Catalog catalog;
    private final Recovery recovery;
    private final Reconciler reconciler;

    // Configuração partilhada por todos os comandos: guarda o servidor onde podem ser executados.
    public CommandHandler(long guildId, LeaderStore store, ExecutorService writes) {
        this(guildId, store, writes, null, null, null, null, null);
    }

    // Com o hub, o registo de réplicas e o catálogo para /replica-token, /replica-remover e /estado.
    public CommandHandler(long guildId, LeaderStore store, ExecutorService writes,
                          PubSubHub hub, ReplicaRegistry registry, Catalog catalog,
                          Recovery recovery, Reconciler reconciler) {
        this.guildId = guildId;
        this.store = store;
        this.writes = writes;
        this.hub = hub;
        this.registry = registry;
        this.catalog = catalog;
        this.recovery = recovery;
        this.reconciler = reconciler;
    }

    // Entrada comum a todos os comandos: verifica o servidor e a autorização antes de tratar o pedido.
    public void handle(SlashCommandInteractionEvent event) {
        if (!event.isFromGuild() || event.getGuild().getIdLong() != guildId) {
            reply(event, "Este comando só pode ser usado no servidor de teste configurado.", true);
            return;
        }

        if (ADMIN_COMMANDS.contains(event.getName()) && !hasAdminRole(event)) {
            reply(event, "Sem permissão: precisas do papel admin-arquivo para executar este comando.", true);
            return;
        }

        try {
            if ("registar".equals(event.getName())) {
                String text = readText(event, "texto");
                event.deferReply().queue(hook -> writes.execute(() -> register(event, hook, text)));
                return;
            }
            if ("rajada".equals(event.getName())) {
                handleBurst(event);
                return;
            }
            if ("recuperar".equals(event.getName())) {
                handleRecovery(event);
                return;
            }
            boolean ephemeral = HELP_COMMANDS.contains(event.getName()) || "replica-token".equals(event.getName());
            reply(event, buildReply(event), ephemeral);
        } catch (IllegalArgumentException exception) {
            reply(event, "Argumentos inválidos: " + exception.getMessage(), true);
        }
    }

    // verifica se o utilizador que executou o comando tem o papel admin-arquivo.
    private boolean hasAdminRole(SlashCommandInteractionEvent event) {
        return event.getMember() != null && event.getMember().getRoles().stream()
                .anyMatch(role -> ADMIN_ROLE_NAME.equals(role.getName()));
    }

    // Encaminha os comandos que não precisam de aguardar escrita ou recuperação.
    private String buildReply(SlashCommandInteractionEvent event) {
        return switch (event.getName()) {
            case "estado" -> handleStatus();
            case "config" -> handleConfig(event);
            case "replica-token" -> handleReplicaToken();
            case "replica-remover" -> handleRemoveReplica(readText(event, "id"));
            case "comandos-lider" -> buildHelp(false);
            case "comandos-admin" -> buildHelp(true);
            default -> throw new IllegalArgumentException("comando desconhecido. Atualiza a lista no Discord.");
        };
    }

    // Tratamento de /comandos-lider e /comandos-admin: gera a ajuda a partir das definições.
    // includeAdmin indica se também deve apresentar os comandos administrativos.
    private String buildHelp(boolean includeAdmin) {
        StringBuilder leaderHelp = new StringBuilder("**Comandos do líder**\n");
        StringBuilder adminHelp = new StringBuilder("\n**Comandos administrativos — papel admin-arquivo**\n");

        for (var definition : CommandDefinitions.createAll()) {
            if (!(definition instanceof SlashCommandData command)) {
                continue;
            }

            boolean adminOnly = ADMIN_COMMANDS.contains(command.getName());
            if (adminOnly && !includeAdmin) {
                continue;
            }

            StringBuilder section = adminOnly ? adminHelp : leaderHelp;
            if (command.getSubcommands().isEmpty()) {
                appendHelpEntry(section, command.getName(), command.getOptions(), command.getDescription());
            } else {
                for (var subcommand : command.getSubcommands()) {
                    appendHelpEntry(section, command.getName() + " " + subcommand.getName(),
                            subcommand.getOptions(), subcommand.getDescription());
                }
            }
        }

        if (includeAdmin) {
            leaderHelp.append(adminHelp);
        }
        return leaderHelp.toString();
    }

    // Auxiliar de /comandos-lider e /comandos-admin: acrescenta a sintaxe e a descrição de um comando à ajuda.
    private void appendHelpEntry(StringBuilder section, String name, List<OptionData> options, String description) {
        section.append("• `/").append(name);
        for (OptionData option : options) {
            String placeholder = option.isRequired() ? "<" + option.getName() + ">" : "[" + option.getName() + "]";
            section.append(" ").append(option.getName()).append(":").append(placeholder);
        }
        section.append("` — ").append(description).append("\n");
    }

    // DEFESA · Onde se cria o token de registo da réplica?
    // Tratamento de /replica-token: a resposta é efémera, só quem pediu vê o token.
    private String handleReplicaToken() {
        if (hub == null) return "O hub de réplicas não está ativo.";
        String token = hub.gerarToken();
        return "Token de réplica (uso único, válido " + Wire.TOKEN_VALIDADE_MS / 60000 + " min):\n`" + token + "`\n"
                + "Arranque: `ReplicaService <id> ws://<host>:" + Wire.PORTO + " <quotaBytes> " + token + "`";
    }

    // Tratamento de /replica-remover <id>: revoga a chave, desliga a réplica e exclui-a da colocação.
    private String handleRemoveReplica(String id) {
        if (hub == null) return "O hub de réplicas não está ativo.";
        try {
            boolean removida = hub.removerReplica(id);
            registry.remover(id);
            return removida ? "Réplica " + id + " removida: chave revogada e excluída da colocação."
                    : "Não existe nenhuma réplica registada com o id " + id + ".";
        } catch (IOException exception) {
            return "Não foi possível atualizar replicas.txt: " + exception.getMessage();
        }
    }

    // DEFESA · Onde se constrói a resposta de estado?
    // Tratamento de /estado: estado e ocupação de cada réplica e totais do catálogo.
    private String handleStatus() {
        if (hub == null) return "O hub de réplicas não está ativo.";
        List<EntradaCatalogo> entradas = catalog.entradas();
        Map<String, Integer> chunksPorReplica = new TreeMap<>();
        int selados = 0, duraveis = 0;
        for (EntradaCatalogo entrada : entradas) {
            if (entrada.estado() == EntradaCatalogo.Estado.DURAVEL) duraveis++; else selados++;
            for (String id : entrada.replicas()) chunksPorReplica.merge(id, 1, Integer::sum);
        }

        StringBuilder texto = new StringBuilder("**Réplicas**\n");
        Set<String> listadas = new TreeSet<>();
        for (ReplicaRegistry.Vista r : registry.vistas()) {
            listadas.add(r.id());
            texto.append("• `").append(r.id()).append("` ").append(r.estado())
                    .append(hub.ligada(r.id()) ? "" : " (desligada)")
                    .append(" — ").append(mb(r.usados())).append("/").append(mb(r.quota()))
                    .append(" — ").append(chunksPorReplica.getOrDefault(r.id(), 0)).append(" chunks\n");
        }
        for (String id : hub.registadas()) {
            if (listadas.add(id)) texto.append("• `").append(id).append("` sem heartbeats — ")
                    .append(chunksPorReplica.getOrDefault(id, 0)).append(" chunks\n");
        }
        if (listadas.isEmpty()) texto.append("(nenhuma)\n");
        texto.append("\n**Catálogo** (R=").append(catalog.r()).append(", ACK necessários=")
                .append(catalog.acksNecessarios()).append(")\n")
                .append("SELADO: ").append(selados).append(" · DURAVEL: ").append(duraveis)
                .append(" · total: ").append(entradas.size());
        Reconciler.Estado estado = reconciler.estado();
        texto.append("\n**Manutenção** · manifesto v").append(estado.manifesto())
                .append(" · < R: ").append(estado.menos()).append(" · = R: ").append(estado.iguais())
                .append(" · > R: ").append(estado.mais()).append(" · reparações em curso: ").append(estado.reparacoes());
        return texto.toString();
    }

    // Formata a ocupação em unidades de 1024 × 1024 bytes para mostrar em /estado.
    private static String mb(long bytes) {
        return String.format(java.util.Locale.ROOT, "%.2f MB", bytes / (1024.0 * 1024.0));
    }

    // Tratamento do comando /config r <n>: valida o subcomando r e confirma o fator de replicação pedido.
    private String handleConfig(SlashCommandInteractionEvent event) {
        if (!"r".equals(event.getSubcommandName())) {
            throw new IllegalArgumentException("usa /config r com o parâmetro n.");
        }
        long replicationFactor = readInteger(event, "n", 1);
        if (catalog == null) return "O hub de réplicas não está ativo.";
        if (replicationFactor > Integer.MAX_VALUE) throw new IllegalArgumentException("R demasiado grande.");
        reconciler.configurarR((int) replicationFactor);
        return "R atualizado para " + replicationFactor + ". A reconciliação vai ajustar as cópias.";
    }

    // DEFESA · Onde o Discord pede uma recuperação parcial?
    // Adia a resposta para que os pedidos FETCH não ocupem a thread do Discord.
    private void handleRecovery(SlashCommandInteractionEvent event) {
        if (recovery == null) {
            reply(event, "O hub de réplicas não está ativo.", true);
            return;
        }
        long de = readInteger(event, "de", 1);
        long ate = readInteger(event, "ate", 1);
        if (de > ate) throw new IllegalArgumentException("de deve ser menor ou igual a ate.");
        event.deferReply().queue(hook -> leituras.execute(() -> recuperar(hook, de, ate)));
    }

    // Mostra os dados, as origens e as falhas de integridade. Usa anexo acima do limite Discord.
    private void recuperar(InteractionHook hook, long de, long ate) {
        try {
            Recovery.Resultado resultado = recovery.recuperarIntervalo(de, ate);
            StringBuilder texto = new StringBuilder("Recuperados " + resultado.registos().size() + " registos.");
            texto.append("\nRéplicas usadas: ").append(resultado.usadas());
            if (!resultado.faltam().isEmpty()) texto.append("\nLSN em falta: ").append(resultado.faltam());
            if (!resultado.integridade().isEmpty()) texto.append("\nFalhas de integridade: ").append(resultado.integridade());
            for (Registo registo : resultado.registos()) {
                texto.append('\n').append(registo.lsn()).append(" | ").append(registo.texto());
            }
            if (texto.length() <= 2000) {
                edit(hook, texto.toString());
            } else {
                hook.editOriginal("Recuperação " + de + "–" + ate + ". Consulta o relatório em anexo.")
                        .setAllowedMentions(List.of())
                        .setFiles(FileUpload.fromData(texto.toString().getBytes(StandardCharsets.UTF_8), "recuperacao.txt"))
                        .queue();
            }
        } catch (IOException exception) {
            edit(hook, "Falha na recuperação: " + exception.getMessage());
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            edit(hook, "Recuperação interrompida.");
        }
    }

    // Grava o texto de /registar no armazenamento partilhado e confirma ao Discord o LSN devolvido.
    private void register(SlashCommandInteractionEvent event, InteractionHook hook, String text) {
        try {
            long lsn = store.registar(event.getUser().getId(), event.getChannel().getId(), text);
            edit(hook, "Registo durável: LSN=" + lsn);
        } catch (IOException exception) {
            writeFailure(hook, exception);
        }
    }

    // A rajada não ocupa a thread de eventos do Discord nem o executor das mensagens normais.
    private void handleBurst(SlashCommandInteractionEvent event) {
        long count = readInteger(event, "n", 1);
        long intervalMs = readInteger(event, "intervaloms", 0);
        String author = event.getUser().getId();
        String channel = event.getChannel().getId();
        event.deferReply().queue(hook -> bursts.execute(() -> {
            long first = 0, last = 0;
            try {
                for (long i = 0; i < count; i++) {
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                    String text = "Rajada " + (i + 1) + "/" + count + " | " + "0123456789abcdef".repeat(16);
                    last = store.registar(author, channel, text);
                    if (i == 0) first = last;
                    if (i + 1 < count && intervalMs > 0) Thread.sleep(intervalMs);
                }
                edit(hook, "Rajada concluída: " + count + " registos; primeiro LSN=" + first + "; último LSN=" + last);
            } catch (IOException exception) {
                writeFailure(hook, exception);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                edit(hook, "Rajada interrompida; último LSN confirmado=" + last);
            }
        }));
    }

    // Atualiza a resposta adiada no Discord sem ativar menções.
    private void edit(InteractionHook hook, String text) {
        hook.editOriginal(text).setAllowedMentions(List.of()).queue(
                message -> { }, error -> System.err.println("Não foi possível enviar a confirmação do registo."));
    }

    // Regista a exceção e avisa que a confirmação falhou, mesmo que a linha já tenha chegado ao diário.
    private void writeFailure(InteractionHook hook, IOException exception) {
        System.err.println("Falha na escrita do arquivo: " + exception.getMessage());
        edit(hook, "Não foi possível confirmar a escrita. O registo pode já estar no log; consulta a consola do líder.");
    }

    // Interrompe a execução de rajadas quando o líder está a encerrar.
    @Override
    public void close() {
        bursts.shutdownNow();
        leituras.shutdownNow();
    }

    // Auxiliar de /registar, /config, /recuperar, /replica-remover e /rajada:
    // lê um argumento obrigatório e verifica se tem o tipo esperado.
    private OptionMapping readOption(SlashCommandInteractionEvent event, String name, OptionType type) {
        OptionMapping option = event.getOption(name);

        if (option == null || option.getType() != type) {
            throw new IllegalArgumentException("o parâmetro " + name + " é obrigatório e deve ser do tipo " + type + ".");
        }
        return option;
    }

    // Auxiliar de /registar e /replica-remover: rejeita texto vazio e preserva o texto original na confirmação.
    private String readText(SlashCommandInteractionEvent event, String name) {
        String value = readOption(event, name, OptionType.STRING).getAsString();

        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " não pode estar vazio.");
        }
        return value;
    }

    // Auxiliar de /config r, /recuperar e /rajada: lê um inteiro e verifica o valor mínimo permitido.
    private long readInteger(SlashCommandInteractionEvent event, String name, long minimum) {
        long value = readOption(event, name, OptionType.INTEGER).getAsLong();

        if (value < minimum) {
            throw new IllegalArgumentException(name + " deve ser maior ou igual a " + minimum + ".");
        }

        return value;
    }

    // Resposta comum a todos os comandos: erros e ajuda ficam visíveis apenas ao autor; o texto ecoado não ativa menções.
    private void reply(SlashCommandInteractionEvent event, String message, boolean ephemeral) {
        var replyAction = event.reply(message.length() <= 2000
                ? message : "Pedido recebido. A confirmação completa segue no ficheiro.")
                .setEphemeral(ephemeral)
                .setAllowedMentions(List.of());

        // Preserva textos longos sem ultrapassar o limite de uma mensagem Discord.
        if (message.length() > 2000) {
            replyAction.addFiles(FileUpload.fromData(message.getBytes(StandardCharsets.UTF_8), "pedido.txt"));
        }

        replyAction.queue(
                hook -> { },
                error -> System.err.println("Não foi possível responder a /" + event.getName() + ".")
        );
    }
}
