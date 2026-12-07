# Bot Discord · Sprint E2-04

O Sprint 4 mantém as cópias cifradas dos registos do Discord, publica um manifesto do catálogo e permite recuperar a partir das réplicas. Usa o [simulador animado](simulador.html) para seguir o fluxo e o guião abaixo para o demonstrar nos três computadores.

## Índice

- [Arquitetura e fluxo](#arquitetura-e-fluxo)
- [Ficheiros, mensagens e configuração](#ficheiros-mensagens-e-configuração)
- [Testes locais e em rede](#testes-locais-e-em-rede)
- [Referência de classes](#referência-de-classes)
- [Defesa e pesquisa no VS Code](#defesa-e-pesquisa-no-vs-code)
- [Diferenças face às entregas anteriores](#diferenças-face-às-entregas-anteriores)
- [Resultados dos ensaios](#resultados-dos-ensaios)
- [Entrega no GitHub](#entrega-no-github)

## Arquitetura e fluxo

| Componente | Onde corre | Papel |
| --- | --- | --- |
| Discord | Servidor de teste | Recebe comandos e mensagens em #arquivo e mostra resultados. |
| Líder | Um processo tpf.LeaderBot no teu PC | Aloja o hub WebSocket, escreve o diário, cifra os chunks e coordena as réplicas. |
| Réplica | Um processo tpf.ReplicaService por ID | Autentica-se, guarda bytes cifrados e responde a pedidos do líder. |

```text
Discord ⇄ líder (no teu PC) → hub TCP 8765
                            ├⇄ A (PC extra 1)
                            ├⇄ B (PC extra 2)
                            └⇄ C e D (processos no teu PC)
```

### Do arranque à autenticação

1. **Líder.** LeaderBot.main lê as variáveis do Discord. RedeReplicas.abrir obtém o bloqueio da pasta, abre o hub e decide se precisa de recuperar o disco. Só depois de o armazenamento ficar pronto é que LeaderBot liga ao Discord.
2. **Réplica.** ReplicaService.main interpreta o ID, URL, quota e token. arrancar abre o WebSocket e volta a ligar se cair. O líder hospeda o hub, e o grupo arranca cada réplica num processo separado.
3. **Prova.** A réplica envia OLA. O hub emite DESAFIO com um nonce. A réplica assina o prefixo do protocolo, o ID e o nonce com Ed25519 e envia PROVA. No primeiro registo o hub persiste a chave pública em replicas.txt, consome o token e só então confirma com REGISTO_OK.
4. **Atividade.** A réplica subscreve o tópico próprio e o de controlo, publica INVENTARIO e envia HB com ocupação, quota e versão do manifesto. A cada silêncio de 6 s passa a SUSPEITA e aos 10 s passa a MORTA, por omissão. O líder mede a latência de ida e volta com as sondas HB?/HB!, usando só o seu relógio monotónico.

### Escrita inicial e durabilidade

1. LeaderStore.registar recebe texto de /registar, /rajada ou #arquivo. Atribui um LSN (*Log Sequence Number*), grava a linha em registos.log e chama force(true) antes de devolver o LSN. Este ACK ao Discord confirma o diário local.
2. LeaderStore.sealOpen sela por tamanho ou prazo. Chunk serializa em binário, acrescenta padding e ChunkCrypto cifra com AES-256-GCM. O chunkId é o SHA-256 dos bytes cifrados, incluindo a tag GCM.
3. EscritaReplicada cria a entrada SELADO e os desafios de posse. ReplicaRegistry escolhe e reserva espaço numa secção sincronizada. O líder envia STORE e a réplica grava primeiro o .hdr, depois o .bin, e devolve ACK.
4. O líder valida o ID autenticado, o hash e o STORE pendente. Catalog.confirmar persiste a cópia e, a partir de max(W_MIN, floor(R/2)+1) ACK, marca DURAVEL. Com R=3 e W_MIN=2, dois ACK dão durabilidade e três completam o alvo. A transição para DURAVEL também desencadeia a publicação do manifesto.

### Manutenção, posse e manifesto

1. Reconciler.ronda corre num executor próprio, por omissão a cada 5 s. Começa por contar as cópias em VIVA e SUSPEITA, ordenar pelos chunks com menos cópias e tratar até 20 chunks por ronda. O destino escolhido tem espaço reservado e ainda não consta do catálogo do chunk.
2. O reconciliador reutiliza os bytes verificados de selados/ ou pede FETCH a uma réplica viva. Verifica o SHA-256 antes de enviar STORE de reparação. Esse ACK segue o mesmo caminho que o da escrita inicial. Quando uma réplica volta, o inventário permite detetar cópias novas, ausentes ou desconhecidas.
3. Com cópias em excesso, a ronda envia DELETE primeiro às ligadas com menos espaço livre. No desafio de posse, consome uma prova aleatória que já tinha sido pré-calculada sobre um intervalo do binário. Um hash diferente ou um timeout gera POSSE_FALHOU, retira a cópia e permite repô-la na ronda seguinte.
4. Manifestos.publicar envia uma imagem do catálogo cifrada a todas as réplicas vivas quando a revisão muda ou quando vence o intervalo periódico. Usa 5 s por omissão para voltar a anunciar o catálogo mesmo sem escritas recentes. Cada réplica grava atomicamente apenas uma versão superior.

### Recuperação parcial e total

| Operação | De onde vêm os bytes | Resultado |
| --- | --- | --- |
| /recuperar de ate | Recovery analisa o catálogo e pede FETCH às réplicas não mortas pela latência medida. | Verifica hash, versão e tag GCM, tenta outra cópia se necessário e devolve os LSN pedidos em ordem, com ausências, origens e falhas. Usa anexo para respostas longas. |
| Recuperação no arranque | RedeReplicas abre o hub com master.key e replicas.txt. Recovery pede manifestos e inventários em tpf-ctl. | Valida e escolhe a maior versão autenticada, fetch dos chunks DURAVEL e reconstrói o diário, a cache e o catálogo. Regista RECUPERADO e retoma no LSN seguinte. |

A ausência de catalogo.txt com master.key presente ativa a recuperação total. Um timeout num FETCH leva à réplica seguinte. Uma resposta adulterada produz INTEGRIDADE e permite descartar a cópia. Se nenhuma cópia dum chunk durável abrir durante a recuperação total, o arranque falha com o intervalo em causa. O grupo pode voltar a ligar outra réplica e tentar novamente.

O manifesto contém o catálogo inteiro, mas a recuperação só repõe os chunks marcados DURAVEL. Com os valores de referência, 5 s até à selagem mais 4 s de uma primeira ronda sem ACK perfazem uma janela nominal de 9 s. Atrasos, novas rondas, falta de réplicas ou falha durante a publicação podem aumentar a janela real. Para medir a perda, compara o diário de referência e os eventos DURAVEL com o diário reconstruído.

### Concorrência

| Estrutura | Proteção no código |
| --- | --- |
| Diário, LSN e chunk aberto | Monitor de LeaderStore serializa a escrita e o temporizador de selagem. A notificação apenas enfileira trabalho. |
| Quota, heartbeat e reservas | Monitor de ReplicaRegistry mantém o cálculo de espaço e a reserva na mesma secção. |
| Catálogo | Métodos sincronizados e entradas imutáveis. A mutação escreve o novo ficheiro antes de publicar a entrada em memória. Uma ronda lê um estado antes ou depois do ACK, nunca a lista de cópias a meio da mutação. |
| Escritas pendentes e ACK | EscritaReplicada usa um executor único para envios, ACK e timeouts de escrita inicial ou reparação. |
| Rondas e inventários | Reconciler usa um executor separado, sem sobrepor rondas. Os workers do hub encaminham respostas por ID e pedido e apenas enfileiram inventários espontâneos. |
| FETCH/POSSE/manifestos em espera | Pedidos guarda janelas concorrentes com filas de resposta. A espera ocorre no chamador fora da thread WebSocket. |
| Versão do manifesto e provas | Manifestos e Desafios sincronizam alterações e persistem o número de versão ou o consumo da prova antes de publicar. |


## Ficheiros, mensagens e configuração

### Ficheiros que podes mostrar

| Local | Ficheiro | Conteúdo |
| --- | --- | --- |
| Líder, em `dados-lider/` | `registos.log` | Diário com LSN, instante, autor, canal e texto em Base64. Base64 é uma codificação reversível. |
| Líder, em `dados-lider/` | `catalogo.txt` | ID de chunk, intervalo de LSN, tamanho, réplicas confirmadas e estado. |
| Líder, em `dados-lider/` | `replicas.txt`, `master.key` e `lider.lock` | Chaves públicas das réplicas registadas, chave mestra local e bloqueio da pasta de dados. |
| Líder, em `dados-lider/selados/`, e réplica, em `dados-<id>/` | `<chunkId>.bin` e `<chunkId>.hdr` | Texto cifrado com tag GCM no binário. Versão de chave, salt e nonce no cabeçalho. |
| Réplica, em `dados-<id>/` | Par de chaves Ed25519 e marca `registada` | Identidade que a réplica reutiliza nas ligações seguintes. |
| Ambos | `dados-lider/eventos-lider.txt` e `eventos-<id>.txt` | Logs para cruzar LSN, chunk e atividade de cada máquina. |

| Líder | desafios.txt, manifesto-versao.txt, lacunas.txt | Provas por consumir, maior versão publicada e lacunas documentadas no último restauro. |
| Réplica | manifesto.bin, quota.txt | Envelope cifrado de maior versão e quota em bytes usada pelo ArquivoCheck. |

### Mensagens do hub

Os campos são texto separado por ponto e vírgula e os bytes vão em Base64. As mensagens do Sprint 4 têm encode/decode em Wire nos dois módulos. Nos retornos, o hub verifica se o campo da réplica coincide com a identidade da ligação. O pedido tem um ID único que é descartado ao fechar a janela.

| Mensagens | Destino | Uso |
| --- | --- | --- |
| OLA, DESAFIO, PROVA, REGISTO_OK, SUB | Réplica ⇄ hub | Autenticação e subscrição dos tópicos. |
| STORE, FETCH, DELETE, MANIFESTO, POSSE?, INVENTARIO? | tpf-r-<id> | Escrita, leitura, remoção, publicação, desafio de posse e inventário dirigido. |
| MANIFESTO?, INVENTARIO? | tpf-ctl | Difusão na recuperação total. |
| ACK, HB, DATA, INVENTARIO, MANIFESTO, POSSE | tpf-lider | Respostas e anúncios das réplicas. O inventário espontâneo usa pedido igual a "-". |
| HB? / HB! | tpf-r-<id> / tpf-lider | Sonda de ida e volta associada ao último heartbeat. |

O envelope publicado é MANIFESTO;versao;chunkId;versaoChave;salt;nonce;dados. A resposta acrescenta replica;pedido após MANIFESTO para que o líder identifique a origem e ignore mensagens atrasadas. O conteúdo cifrado é UTF-8 com a linha TPF-MANIFESTO-1;versao, seguida das linhas de catalogo.txt. A versão exterior tem de coincidir com a versão dentro do conteúdo autenticado por GCM. manifesto.bin guarda o envelope e manifesto-versao.txt guarda o contador no líder.

### Comandos no Discord

| Comando | Resultado |
| --- | --- |
| /registar texto:… | Guarda texto e devolve o LSN local. |
| /estado | Mostra réplicas, ocupação, manifesto, chunks em cada grupo <R, =R e >R e reparações em curso. |
| /recuperar de:… ate:… | Devolve os LSN lidos das réplicas, origens, lacunas e falhas de integridade. |
| /config r n:… | Altera R em execução. Requer admin-arquivo. |
| /rajada n:… intervaloms:… | Gera registos sintéticos. Requer admin-arquivo. |
| /replica-token, /replica-remover id:… | Autoriza novo ID ou revoga a chave de uma réplica. Requer admin-arquivo. |

### Valores por omissão

| Configuração JVM | Padrão | Efeito |
| --- | --- | --- |
| `-Dtpf.porto`, `-Dtpf.dataDir` | `8765`, `dados-lider` | Porto do hub e pasta de trabalho dos dados do líder. |
| `-Dtpf.r`, `-Dtpf.wMin` | `3`, `2` | Alvo de cópias e mínimo absoluto de ACK para durabilidade. |
| `-Dtpf.periodoHbMs`, `-Dtpf.suspeitaMs`, `-Dtpf.mortaMs` | `2000`, `6000`, `10000` | Intervalo de envio e limiares de silêncio em milissegundos. |
| `-Dtpf.selagemMs`, `-Dtpf.chunkMaxBytes`, `-Dtpf.padBytes` | `5000`, `65536`, `4096` | Prazo de selagem, limite de bytes antes do padding e alinhamento. |
| `-Dtpf.ackTimeoutMs`, `-Dtpf.maxRondas` | `4000`, `3` | Prazo por ronda e número máximo de rondas de envio. |

| -Dtpf.reconciliacao, -Dtpf.manifesto | 5000, 5000 | Intervalo da ronda e publicação periódica em ms. |
| -Dtpf.esperaManifesto, -Dtpf.reparacoes | 10000, 20 | Janela de recolha e limite de chunks por ronda. |
| DESAFIOS_POR_CHUNK, DESAFIO_BYTES | 8, 1024 | Provas pré-calculadas e tamanho máximo do intervalo. |

Os READMEs do E2-03 documentam os detalhes do protocolo, os formatos e as restantes opções. [Líder](../E2-S3-BotDiscord/tpf-lider/README.md) · [Réplica](../E2-S3-BotDiscord/tpf-replica/README.md)

## Testes locais e em rede

### Testes automatizados

Usar Java 17+ e Maven. Na pasta `tpf-lider`, correr `mvn test`. Os testes do líder usam o armazenamento local e simulam os eventos do Discord. Cobrem o diário e o reinício, a cifra, os comandos, a autenticação, a colocação, as reservas, o catálogo, a versão autenticada do manifesto e o consumo de desafios. Para compilar a réplica, correr `mvn -q package` na pasta `tpf-replica`.

### Preparar o líder e as réplicas

1. Abrir `tpf-lider/pom.xml` no IntelliJ. Copiar `tpf-lider/config/LeaderBot.run.xml.example` para `.run/LeaderBot Config.run.xml` dentro do módulo e preencher `DISCORD_TOKEN` e `DISCORD_GUILD_ID` na cópia local.
2. Confirmar que o bot está instalado no servidor de teste, com acesso ao canal `#arquivo`, e que a pessoa que vai emitir os tokens tem o papel `admin-arquivo`. Ativar *Message Content Intent* na configuração do bot para receber o conteúdo das mensagens do canal.
3. Executar `LeaderBot Config`, com `tpf.LeaderBot` como classe principal e `tpf-lider` como pasta de trabalho. Confirmar na consola o evento `HUB` com o porto de escuta. O porto TCP por omissão é `8765`. Se o líder usar `-Dtpf.porto`, atualizar também os endereços das réplicas e o teste de rede.
4. Em cada PC que vai correr uma réplica, abrir um terminal em `tpf-replica` e executar `mvn -q package` antes da apresentação. Para cada primeiro registo, gerar um token com `/replica-token`, substituir o respetivo `TOKEN_*` nos comandos abaixo e entregá-lo em privado. O token do bot Discord é usado no líder.

Depois do primeiro registo, usar o mesmo ID e a mesma pasta `dados-<id>` para conservar a chave privada dessa réplica. Nos arranques seguintes, omitir o token. Se uma réplica que foi registada no ensaio local mudar de computador, transferir em privado a sua pasta `dados-<id>` e usar o mesmo ID no computador novo. A `master.key` pertence ao líder.

### Ensaio num só PC

Com o líder a correr, abrir quatro terminais na pasta `tpf-replica` e executar um comando em cada terminal. `localhost` aponta para a máquina onde a réplica está a correr.

```text
java -cp target/classes tpf.ReplicaService A ws://localhost:8765 8388608 TOKEN_A
java -cp target/classes tpf.ReplicaService B ws://localhost:8765 2097152 TOKEN_B
java -cp target/classes tpf.ReplicaService C ws://localhost:8765 4194304 TOKEN_C
java -cp target/classes tpf.ReplicaService D ws://localhost:8765 6291456 TOKEN_D
```

No Discord, confirmar `/estado` com as quatro réplicas em `VIVA`. Enviar `/registar texto:teste-local` e anotar o LSN devolvido. Aguardar a selagem, que por omissão ocorre ao fim de cerca de cinco segundos para um chunk pequeno. Procurar `SELADO`, `ACK` e `DURAVEL` no log do líder para associar o LSN ao `chunkId` e confirmar os três destinos dessa escrita.

Na validação local da base, os dois módulos compilaram para Java 17 e passaram os 29 testes do líder. O hub e os quatro processos de réplica correram num só computador, ligados pelo IPv4 de rede local da máquina. Os quatro IDs ficaram em `VIVA`, o chunk atingiu `DURAVEL` e os três pares `.bin`/`.hdr` confirmados eram iguais byte a byte aos do líder.

### Apresentação em três PCs

| Computador | Processos na apresentação | Endereço usado pelas réplicas |
| --- | --- | --- |
| PC do líder | `LeaderBot` e réplica `C`. Arrancar `D` depois da primeira escrita demonstrada. | `ws://localhost:8765` |
| PC extra 1 | Réplica `A` | IPv4 do PC do líder, porto `8765` |
| PC extra 2 | Réplica `B` | IPv4 do PC do líder, porto `8765` |

Ligar os três PCs a uma rede que permita comunicações entre eles. No PC do líder, usar `ipconfig` para obter o IPv4 do adaptador ligado a essa rede. Em cada um dos dois PCs extra, com o líder em execução, confirmar o acesso ao porto do hub. Substituir `192.168.1.50` pelo IPv4 do líder.

```powershell
Test-NetConnection -ComputerName 192.168.1.50 -Port 8765
```

O resultado esperado nos dois PCs é `TcpTestSucceeded: True`. Se algum falhar, verificar o endereço e o porto, se a firewall do líder permite TCP `8765` a partir desse PC e se a rede permite comunicação entre clientes. Confirmar este passo na rede da apresentação antes da defesa.

Nos PCs extra, executar a linha correspondente na pasta `tpf-replica`. No PC do líder, arrancar `C` num terminal separado com o comando do ensaio local.

```text
# PC extra 1
java -cp target/classes tpf.ReplicaService A ws://192.168.1.50:8765 8388608 TOKEN_A

# PC extra 2
java -cp target/classes tpf.ReplicaService B ws://192.168.1.50:8765 2097152 TOKEN_B
```

### Guião da demonstração e recolha de evidência

1. Mostrar a consola de `A` no PC extra 1 e a de `B` no PC extra 2. Para a primeira escrita, usar `R = 3` e só `A`, `B` e `C` disponíveis. Confirmar as três em `VIVA` com `/estado`. Se `D` já se ligou neste arranque, parar o processo se necessário e aguardar que passe a `MORTA` antes de enviar o registo.
2. Executar `/registar texto:teste-grupo` e anotar o LSN. Em `dados-lider/eventos-lider.txt`, mostrar o `SELADO` que contém esse LSN e os três `ACK`, incluindo os de `A` e `B` para o mesmo `chunkId`. Mostrar também `DURAVEL`, que pode surgir antes do terceiro ACK.
3. Nos dois PCs extra, mostrar o evento `STORE` e os ficheiros `<chunkId>.bin` e `<chunkId>.hdr` nas pastas `dados-A` e `dados-B`, respetivamente. O identificador deve coincidir com o mostrado pelo líder. Este passo demonstra a transferência do mesmo chunk para os dois computadores.
4. Arrancar `D` no PC do líder com o comando do ensaio local e mostrar `/estado` com `A`, `B`, `C` e `D` em `VIVA`. A topologia fica então pronta para os ensaios da ficha que exigem quatro réplicas.
5. Se o grupo quiser mostrar a deteção de perda de ligação na base atual, terminar `A` com `Ctrl+C`, verificar `MORTA` em `/estado` após cerca de dez segundos sem heartbeat e voltar a arrancar `A` com a mesma pasta de dados. Confirmar que volta a `VIVA`. Guardar a topologia, a saída de `/estado` e os logs com o mesmo identificador de ensaio.


### Ensaiar a manutenção e a recuperação

- Com A, B, C e D em VIVA, usa /recuperar de ate para confirmar uma leitura e comparar os LSN com o diário. Em seguida usa /config r n para passar por 2, 4 e 3 e aguarda /estado convergir. Verifica REPARACAO, ACK, EXCESSO e REMOVIDO no log.
- Se terminares temporariamente A com Ctrl+C, mostra SUSPEITA e depois MORTA. Mostra o STORE de reparação noutra réplica e o ACK. Arranca novamente A com a mesma pasta para ver REGRESSO e INVENTARIO.
- Para ensaiar perda do disco sem tocar nos dados existentes, usa uma pasta de recuperação nova. Pára o líder de teste, mantém as réplicas e copia apenas master.key e replicas.txt para essa pasta. Aponta -Dtpf.dataDir para o novo destino, usa o mesmo porto e espera pela mensagem RECUPERADO. Mostra os dois ficheiros reconstruídos e faz uma nova escrita para verificar o LSN seguinte.
- Antes da apresentação, confirma Test-NetConnection nos dois PCs extra. Os ensaios automáticos abaixo usam processos Java independentes num único PC e não substituem esta medição na rede da sala.

### Executar o laboratório e o ArquivoCheck

A partir de tpf-replica, compila primeiro com mvn -q package. Depois, num PowerShell na pasta tpf-lider:

```powershell
mvn test-compile dependency:build-classpath "-Dmdep.outputFile=target/deps.txt"
$cp = "target/test-classes;target/classes;$(Get-Content target/deps.txt -Raw)"
$replica = (Resolve-Path ../tpf-replica/target/classes).Path
New-Item -ItemType Directory -Force ensaios-locais | Out-Null
java "-Dtpf.chunkMaxBytes=4096" -cp $cp tpf.LaboratorioE204 manutencao ensaios-locais/manutencao $replica 127.0.0.1 18765
```

Cada execução exige uma pasta nova. Os modos do laboratório são manutencao, recuperacao, colocacao, falha-replica, falha-lider, falha1, falha3 e falha4. Para repetir a variante do manifesto antigo usa recuperacao com -Dtpf.falha5=true e uma janela de manifesto suficiente para iniciar as outras três réplicas. Para colocação muda -Dtpf.alfa entre 0, 1 e 2. Para a rajada com falha de réplica muda -Dtpf.ensaioReplica entre A, B e C. Para a variante 11(e) usa falha-lider com -Dtpf.ensaioManifestoAntigo=true. Os testes unitários cobrem as falhas 2 e 6.

O analisador pode ser executado apenas com as classes compiladas do líder. A pasta de cada réplica pode ser a sua pasta de trabalho ou dados-<id>.

```powershell
java -cp target/classes tpf.ArquivoCheck ensaios-locais/manutencao/dados-lider ensaios-locais/manutencao/A ensaios-locais/manutencao/B ensaios-locais/manutencao/C ensaios-locais/manutencao/D ensaios-locais/manutencao/dados-lider/falhas.txt
```

Para medir perdas, coloca registos-referencia.log e eventos-referencia.txt (capturados antes da perda) na pasta analisada do líder. falhas.txt tem replica;instante por linha, com instante em milissegundos Unix ou ISO-8601. O relatório tem durabilidade, replicação final, ocupação, reparações, zero-knowledge e integridade. A zero-knowledge procura textos completos do diário com mais de oito caracteres. A quota ignorada pelo líder pode resultar em recusas QUOTA na réplica, que ainda aplica o seu limite físico.

### Falhas injetadas

| Propriedade JVM | Processo | Efeito em ensaio |
| --- | --- | --- |
| -Dtpf.falha1=true | Líder | Desliga a reserva de espaço. A réplica mantém o seu limite e pode recusar STORE sobrepostos. |
| -Dtpf.falha2=true | Líder | Faz o ID do chunk sobre plaintext. O binário recebido não satisfaz esse ID. |
| -Dtpf.falha3=true | Réplica | Envia ACK antes de gravar e termina o processo com código 73. |
| -Dtpf.falha4=true | Líder | Conta só VIVA ao decidir uma reparação. |
| -Dtpf.falha5=true | Líder | Escolhe a primeira versão autenticada em vez da maior. |
| -Dtpf.falha6=true | Líder | Fixa o nonce do chunk a zero. Neste código o salt continua novo e o HKDF continua a derivar uma chave diferente por chunk. O teste verifica a repetição do nonce. |


## Referência de classes

### Módulo do líder

#### Discord e arranque

| Classe | Responsabilidade | Métodos para seguir no código |
| --- | --- | --- |
| [`LeaderBot`](tpf-lider/src/main/java/tpf/LeaderBot.java) | Arranca o processo líder, liga ao Discord e aloja o hub. | `main` lê as variáveis de ambiente. `startConnection` abre o armazenamento e liga o JDA. `RedeReplicas` arranca o hub, trata a recuperação de arranque e encaminha mensagens. `onReady` regista comandos e `close` fecha os serviços. |
| [`CommandDefinitions`](tpf-lider/src/main/java/tpf/CommandDefinitions.java) | Declara os nomes e argumentos dos comandos slash. | `createAll` agrega as definições. Os métodos `create…Command` constroem cada comando e `requiredInteger` define um argumento inteiro obrigatório. |
| [`CommandHandler`](tpf-lider/src/main/java/tpf/CommandHandler.java) | Verifica permissões e trata comandos Discord. | `handle` valida o servidor e o papel. `register` chama o armazenamento, `handleBurst` gera uma rajada, `handleStatus` monta o resumo e `handleReplicaToken`/`handleRemoveReplica` gerem o acesso. `handleConfig` altera R e `handleRecovery` encaminha a leitura para `Recovery`. |
| [`ArchiveMessageHandler`](tpf-lider/src/main/java/tpf/ArchiveMessageHandler.java) | Trata mensagens humanas em `#arquivo` no servidor configurado. | `isArchiveMessage` filtra os eventos e `handle` envia a escrita para o executor. |

#### Armazenamento e cifra

| Classe | Responsabilidade | Métodos para seguir no código |
| --- | --- | --- |
| [`LeaderStore`](tpf-lider/src/main/java/tpf/LeaderStore.java) | Mantém o diário local, o próximo LSN e o chunk aberto. | `registar` escreve e força o diário para disco. `schedule` trata o prazo de selagem, `sealOpen` cifra e grava, `aoSelar` liga a notificação à replicação. `readJournal` lê os dados locais no arranque. |
| [`Registo`](tpf-lider/src/main/java/tpf/Registo.java) | Representa uma mensagem guardada, com LSN, instante, autor, canal e texto. | `toLine`/`fromLine` convertem o formato de diário. `binarySize` calcula o espaço usado no chunk. |
| [`Chunk`](tpf-lider/src/main/java/tpf/Chunk.java) | Agrupa registos consecutivos e define o respetivo formato binário. | `add` acrescenta e valida o próximo LSN. `seal` serializa e acrescenta padding. `read` reconstrói os registos e valida o formato. |
| [`ChunkCrypto`](tpf-lider/src/main/java/tpf/ChunkCrypto.java) | Deriva a chave de cada chunk e executa AES-256-GCM. | `deriveKey` aplica HKDF, `aad` prepara metadados autenticados, `seal` cifra e calcula o ID, `open` verifica o hash antes da autenticação GCM. `hash` calcula SHA-256. |
| [`MasterKey`](tpf-lider/src/main/java/tpf/MasterKey.java) | Gere a chave mestra local. | `loadOrCreate` lê ou cria 32 bytes e restringe o acesso ao dono. |
| [`Sealed`](tpf-lider/src/main/java/tpf/Sealed.java) | Representa o conteúdo cifrado e o cabeçalho. | `save` publica o `.hdr` antes do `.bin`. `load` lê o par. Os acessores de arrays devolvem cópias. |

#### Rede, colocação e catálogo

| Classe | Responsabilidade | Métodos para seguir no código |
| --- | --- | --- |
| [`PubSubHub`](tpf-lider/src/main/java/tpf/PubSubHub.java) | Mantém as sessões WebSocket, as identidades autorizadas e os tópicos. | `tratarOla` emite um desafio. `tratarProva` confirma a autenticação. `tratarAutenticada` controla os tópicos. `publish` entrega publicações e `gerarToken` autoriza o primeiro registo. |
| [`ReplicaRegistry`](tpf-lider/src/main/java/tpf/ReplicaRegistry.java) | Mantém estado, ocupação e reservas de cada réplica. | `onHeartbeat` atualiza a atividade e a quota, `atualizarEstados` reavalia o silêncio, `reserveAndChoose` escolhe e reserva, `confirmarReserva`/`libertar` fecham a reserva e `vistas` produz dados para consulta. |
| [`HeartbeatMonitor`](tpf-lider/src/main/java/tpf/HeartbeatMonitor.java) | Calcula o estado a partir do último heartbeat. | `registar` guarda o instante, `ultimo` consulta-o e `estado` usa os limiares de silêncio. |
| [`Placement`](tpf-lider/src/main/java/tpf/Placement.java) | Seleciona destinos por rendezvous hashing ponderado pelo espaço livre. | `choose` aplica filtros e ordena candidatas. `pontuacao` pesa o espaço. `uniforme` calcula um valor determinístico pelo par chunk/réplica. |
| [`EscritaReplicada`](tpf-lider/src/main/java/tpf/EscritaReplicada.java) | Coordena escritas em curso e as confirmações das réplicas. | `onSelado`/`onAck` enfileiram eventos. `iniciar` regista o chunk, `ronda` envia `STORE`, `tratarAck` valida respostas e `expirar` decide se ainda há tentativas. |
| [`Catalog`](tpf-lider/src/main/java/tpf/Catalog.java) | Mantém e persiste o índice local dos chunks. | `adicionar` regista o chunk selado. `confirmar` atualiza cópias e durabilidade. `acksNecessarios` calcula o limiar. `entradas`/`copias` consultam o estado e `gravarAtomico` persiste-o. |
| [`EntradaCatalogo`](tpf-lider/src/main/java/tpf/EntradaCatalogo.java) | Representa uma linha imutável do índice. | `com` cria uma nova entrada ao atualizar cópias ou estado. `toLinha`/`fromLinha` escrevem e leem a representação em texto. |
| [`Eventos`](tpf-lider/src/main/java/tpf/Eventos.java) | Regista eventos do líder. | `registar` acrescenta uma linha ao log e escreve o evento na consola. |
| [`Ficheiros`](tpf-lider/src/main/java/tpf/Ficheiros.java) | Centraliza a substituição atómica de ficheiros. | `escreverAtomico` grava num temporário, força a escrita e move para o destino. |
| [`Mensagens`](tpf-lider/src/main/java/tpf/Mensagens.java) | Define o formato de mensagens que o hub utiliza. | `parse`/`formatar` convertem cada tipo. Os auxiliares tratam campos, Base64 e SHA-256. |
| [`Wire`](tpf-lider/src/main/java/tpf/Wire.java) | Define os parâmetros JVM e os nomes dos tópicos no líder. | `topicoReplica` constrói o tópico dirigido a um ID. |

#### Serviços acrescentados no E2-04

| Classe | Responsabilidade | Métodos para seguir |
| --- | --- | --- |
| [RedeReplicas](tpf-lider/src/main/java/tpf/RedeReplicas.java) | Ciclo de vida do líder distribuído e encaminhamento do protocolo. | abrir, arrancar, fromReplica, heartbeat e receberInventario. |
| [Reconciler](tpf-lider/src/main/java/tpf/Reconciler.java) | Manutenção das cópias e verificações periódicas. | ronda, repararSubreplicados, removerExcesso, desafiarPosse, aplicarInventario e estado. |
| [Desafios](tpf-lider/src/main/java/tpf/Desafios.java) | Provas persistidas de posse com nonce de uso único. | criar, disponivel, consumir e gravar. |
| [Manifestos](tpf-lider/src/main/java/tpf/Manifestos.java) | Serialização cifrada e versões do catálogo. | publicar, atualizarReplica, abrir, adiantar e paraSelado. |
| [Pedidos](tpf-lider/src/main/java/tpf/Pedidos.java) | Correlaciona pedidos dirigidos e difusões com respostas. | pedir, difundir e receber. |
| [Recovery](tpf-lider/src/main/java/tpf/Recovery.java) | Leitura parcial e reconstrução total do líder. | recuperarIntervalo, pedirChunk, escolherManifesto, recuperarTudo e invalidar. |
| [ArquivoCheck](tpf-lider/src/main/java/tpf/ArquivoCheck.java) | Analisa pastas de evidência sem abrir ligações. | main, durabilidade, replicacao, ocupacao, reparacoes, zeroKnowledge e integridade. |

### Módulo da réplica

| Classe | Responsabilidade | Métodos para seguir no código |
| --- | --- | --- |
| [`ReplicaService`](tpf-replica/src/main/java/tpf/ReplicaService.java) | Corre uma réplica e guarda os ficheiros cifrados. | `main` valida os argumentos. `arrancar` abre a ligação e gere as novas tentativas. `responderDesafio` assina, subscreve e envia o inventário. `confirmarRegisto` grava a marca local. `heartbeat` anuncia atividade. `guardar` processa `STORE`, `buscar` responde a `FETCH`, `guardarManifesto` guarda a versão superior e `provarPosse` responde a um desafio. |
| [`Ligacao`](tpf-replica/src/main/java/tpf/Ligacao.java) | Encapsula o cliente WebSocket. | `abrir` cria a ligação. `enviar` encadeia os envios. Os callbacks juntam fragmentos e notificam o fecho ou erro. |
| [`Chaves`](tpf-replica/src/main/java/tpf/Chaves.java) | Gere o par Ed25519 da réplica. | `lerOuCriar` conserva a identidade entre arranques. `publicaB64` prepara a chave pública para o primeiro registo. |
| [`Eventos`](tpf-replica/src/main/java/tpf/Eventos.java) | Regista a atividade da réplica. | `registar` escreve no log de eventos desta réplica e na consola. |
| [`Ficheiros`](tpf-replica/src/main/java/tpf/Ficheiros.java) | Centraliza a escrita atómica na réplica. | `escreverAtomico` é usado nos ficheiros do chunk, nas chaves e na marca de registo. |
| [`Mensagens`](tpf-replica/src/main/java/tpf/Mensagens.java) | Interpreta as mensagens do líder e prepara as respostas. | `parse`/`formatar` mantêm o formato textual compatível com o hub. |
| [`Wire`](tpf-replica/src/main/java/tpf/Wire.java) | Define os intervalos de heartbeat e de novas tentativas e os nomes dos tópicos. | `topicoReplica` constrói o tópico a subscrever para o próprio ID. |

## Defesa e pesquisa no VS Code

Abre a pasta `E2-S4-BotDiscord` no VS Code. Usa **Ctrl+Shift+F** para procurar em todos os ficheiros Java e **Ctrl+F** para procurar num ficheiro aberto. Para listar as perguntas no código, procura `DEFESA ·` e põe `**/*.java` no campo **Ficheiros a incluir**. Para saltar a uma pergunta específica, copia a frase da tabela. Cada comentário fica imediatamente acima da declaração respetiva ou do comentário que já descreve o método.

Por exemplo, **Onde iniciam as réplicas?** leva a `ReplicaService.main`, chamado pelo comando Java em cada PC. Segue a chamada a `arrancar` para mostrar onde esse processo abre o WebSocket. Se a pergunta for sobre o ponto em que o líder passa a aceitar ligações, segue `RedeReplicas.arrancar`.

| Frase a pesquisar | Classe e método |
| --- | --- |
| `Onde arranca o hub das réplicas?` | [`RedeReplicas.arrancar`](tpf-lider/src/main/java/tpf/RedeReplicas.java#L93) |
| `Onde assina a réplica o desafio?` | [`ReplicaService.responderDesafio`](tpf-replica/src/main/java/tpf/ReplicaService.java#L170) |
| `Onde chegam as mensagens das réplicas?` | [`RedeReplicas.fromReplica`](tpf-lider/src/main/java/tpf/RedeReplicas.java#L124) |
| `Onde corre a ronda de reconciliação?` | [`Reconciler.ronda`](tpf-lider/src/main/java/tpf/Reconciler.java#L58) |
| `Onde é atribuído o LSN?` | [`LeaderStore.registar`](tpf-lider/src/main/java/tpf/LeaderStore.java#L164) |
| `Onde é construído o AAD?` | [`ChunkCrypto.aad`](tpf-lider/src/main/java/tpf/ChunkCrypto.java#L39) |
| `Onde é enviado o heartbeat?` | [`ReplicaService.heartbeat`](tpf-replica/src/main/java/tpf/ReplicaService.java#L203) |
| `Onde é guardado o catálogo?` | [`Catalog.gravarAtomico`](tpf-lider/src/main/java/tpf/Catalog.java#L93) |
| `Onde é iniciado o líder?` | [`LeaderBot.main`](tpf-lider/src/main/java/tpf/LeaderBot.java#L36) |
| `Onde é publicado o manifesto?` | [`Manifestos.publicar`](tpf-lider/src/main/java/tpf/Manifestos.java#L56) |
| `Onde é reconstruído o líder depois da perda do disco?` | [`Recovery.recuperarTudo`](tpf-lider/src/main/java/tpf/Recovery.java#L150) |
| `Onde é verificado o hash antes de decifrar um DATA?` | [`Recovery.pedirChunk`](tpf-lider/src/main/java/tpf/Recovery.java#L79) |
| `Onde fica guardado o manifesto na réplica?` | [`ReplicaService.guardarManifesto`](tpf-replica/src/main/java/tpf/ReplicaService.java#L353) |
| `Onde grava a réplica o chunk?` | [`ReplicaService.guardar`](tpf-replica/src/main/java/tpf/ReplicaService.java#L219) |
| `Onde iniciam as réplicas?` | [`ReplicaService.main`](tpf-replica/src/main/java/tpf/ReplicaService.java#L62) |
| `Onde lê o líder um intervalo de LSN a partir das réplicas?` | [`Recovery.recuperarIntervalo`](tpf-lider/src/main/java/tpf/Recovery.java#L55) |
| `Onde o Discord pede uma recuperação parcial?` | [`CommandHandler.handleRecovery`](tpf-lider/src/main/java/tpf/CommandHandler.java#L228) |
| `Onde passa um chunk a DURAVEL?` | [`Catalog.confirmar`](tpf-lider/src/main/java/tpf/Catalog.java#L60) |
| `Onde responde a réplica a um FETCH?` | [`ReplicaService.buscar`](tpf-replica/src/main/java/tpf/ReplicaService.java#L311) |
| `Onde são ignoradas as respostas fora do pedido?` | [`Pedidos.receber`](tpf-lider/src/main/java/tpf/Pedidos.java#L27) |
| `Onde são pré-calculados os desafios de posse?` | [`Desafios.criar`](tpf-lider/src/main/java/tpf/Desafios.java#L45) |
| `Onde se abre a ligação da réplica ao líder?` | [`ReplicaService.arrancar`](tpf-replica/src/main/java/tpf/ReplicaService.java#L109) |
| `Onde se altera R durante a execução?` | [`Catalog.configurarR`](tpf-lider/src/main/java/tpf/Catalog.java#L98) |
| `Onde se autentica a réplica no líder?` | [`PubSubHub.tratarProva`](tpf-lider/src/main/java/tpf/PubSubHub.java#L210) |
| `Onde se autentica a versão do manifesto?` | [`Manifestos.abrir`](tpf-lider/src/main/java/tpf/Manifestos.java#L97) |
| `Onde se cifra o chunk e se calcula o seu ID?` | [`ChunkCrypto.seal`](tpf-lider/src/main/java/tpf/ChunkCrypto.java#L46) |
| `Onde se constrói a resposta de estado?` | [`CommandHandler.handleStatus`](tpf-lider/src/main/java/tpf/CommandHandler.java#L174) |
| `Onde se correm as seis verificações da ficha?` | [`ArquivoCheck.main`](tpf-lider/src/main/java/tpf/ArquivoCheck.java#L29) |
| `Onde se cria o token de registo da réplica?` | [`CommandHandler.handleReplicaToken`](tpf-lider/src/main/java/tpf/CommandHandler.java#L152) |
| `Onde se deteta uma réplica suspeita ou morta?` | [`HeartbeatMonitor.estado`](tpf-lider/src/main/java/tpf/HeartbeatMonitor.java#L31) |
| `Onde se envia o STORE?` | [`EscritaReplicada.ronda`](tpf-lider/src/main/java/tpf/EscritaReplicada.java#L103) |
| `Onde se escolhe a versão mais alta do manifesto?` | [`Recovery.escolherManifesto`](tpf-lider/src/main/java/tpf/Recovery.java#L123) |
| `Onde se escolhem as réplicas e se reserva espaço?` | [`ReplicaRegistry.reserveAndChoose`](tpf-lider/src/main/java/tpf/ReplicaRegistry.java#L88) |
| `Onde se removem as cópias em excesso?` | [`Reconciler.removerExcesso`](tpf-lider/src/main/java/tpf/Reconciler.java#L123) |
| `Onde se reparam cópias perdidas?` | [`Reconciler.repararSubreplicados`](tpf-lider/src/main/java/tpf/Reconciler.java#L67) |
| `Onde se sela um chunk?` | [`LeaderStore.sealOpen`](tpf-lider/src/main/java/tpf/LeaderStore.java#L202) |
| `Onde se sincroniza um inventário com o catálogo?` | [`Reconciler.aplicarInventario`](tpf-lider/src/main/java/tpf/Reconciler.java#L191) |
| `Onde se valida um ACK?` | [`EscritaReplicada.tratarAck`](tpf-lider/src/main/java/tpf/EscritaReplicada.java#L162) |
| `Onde se verifica a prova de posse recebida?` | [`Reconciler.desafiarPosse`](tpf-lider/src/main/java/tpf/Reconciler.java#L149) |
| `Onde se verifica o hash antes de decifrar?` | [`ChunkCrypto.open`](tpf-lider/src/main/java/tpf/ChunkCrypto.java#L76) |

## Diferenças face às entregas anteriores

O [E2-01](../E2-BotDiscord/tpf-lider/README.md) introduziu os comandos Discord. O [E2-02](../E2-S2-BotDiscord/tpf-lider/README.md) acrescentou o diário, a selagem e a cifra. No [E2-03](../E2-S3-BotDiscord/tpf-lider/README.md) o líder passou a colocar chunks em réplicas autenticadas e a confirmar a durabilidade por ACK. O E2-04 acrescenta manutenção depois da escrita, catálogo cifrado nas réplicas, recuperação a partir delas, configuração dinâmica e análise dos ensaios.

### Questões da ficha E2-04

1. **O que torna os dados recuperáveis?** O catálogo diz que intervalos de LSN existem, qual o ID de cada chunk, onde procurar e quais atingiram DURAVEL. Só os chunks cifrados e os inventários não fornecem esse índice nem a evidência de durabilidade.
2. **O que acontece a c1 com o regresso de A e v1?** O inventário pode acrescentar a cópia reencontrada. Com quatro cópias e R=3, a ronda remove uma segundo o espaço livre. O líder ignora v1 se autenticar uma versão maior. Alterar a versão exterior de v1 não muda a versão cifrada, e só quem tem a chave mestra pode produzir a tag correta.
3. **O que uma réplica vê de v3?** A versão exterior, o tamanho e os metadados públicos do envelope, como o hash, salt e nonce. O conteúdo do catálogo fica cifrado. A expressão zero-knowledge na ficha refere-se ao conteúdo dos registos, não esconde todos os metadados.
4. **Porquê hash sobre a cifra?** Uma réplica consegue verificar o ID sem plaintext nem chave. Calcular o ID em claro faria o STORE falhar a comparação e permitiria comparar candidatos do texto com um ID público. O teste falha2TrocaHashEImpedeAbrir demonstra a divergência.
5. **Onde estão AAD, hash e escolha de versão?** ChunkCrypto.aad inclui versão, salt e nonce. ChunkCrypto.open verifica o hash antes da tag GCM. Recovery.escolherManifesto compara as versões só após Manifestos.abrir verificar o conteúdo autenticado.
6. **Que risco há durante um ACK?** Uma leitura da lista a meio da mutação poderia contar uma cópia com um estado antigo e mandar um STORE ou DELETE desnecessário. Catalog sincroniza a mutação e publica a entrada imutável depois da gravação atómica. O executor da escrita serializa a contabilidade de reservas por ACK.
7. **Porquê continuar a contar SUSPEITA?** Um atraso curto de rede pode passar sozinho. A Falha 4 retira-a da contagem e faz o reconciliador tentar um STORE extra antes de ocorrer morte.
8. **Que se perdeu com a perda do disco?** Na reprodução local dos 95 LSN, o líder recuperou 1–90 e a referência registou 91–95 como nunca selados. Para o cenário de paragem durante a rajada, lê as contagens medidas na tabela de ensaios e cruza-as com os eventos SELADO e DURAVEL.
9. **Porquê pré-calcular e gastar cada desafio uma vez?** O líder conhece o digest esperado mesmo quando perde a cache local. O nonce muda a prova, e persistir o consumo antes do envio impede repetir um desafio após timeout ou reinício.
10. **Que muda com vários candidatos a líder?** Partilhar a chave permite que mais de um produza manifestos válidos. Dois líderes poderiam atribuir os mesmos LSN, emitir versões divergentes e dar ordens contraditórias de DELETE. Seria preciso um mecanismo para escolher e isolar o escritor ativo.


## Resultados dos ensaios

Ensaios locais executados em 6 de dezembro de 2026 com processos Java independentes ligados pelo IPv4 de um único PC Windows. Os **35 testes Maven** passaram. Para reduzir a espera dos ensaios locais, usaram-se HB de 180 ms, estados aos 850/1900 ms, conciliação de 180 ms, selagem de 800 ms, limite de chunk de 4096 bytes e ACK de 1000 ms, salvo a Falha 1 (limite de 1536 bytes). As rajadas de 11(b), 11(c) e 11(e) mantiveram os intervalos de 50, 100 e 100 ms. Na colocação reduziram-se as quotas para atingir SUBREPLICADO em 400 registos. O silêncio da Falha 4 foi injetado no envio de HB em vez de usar um sinal POSIX.

Os ficheiros locais de evidência estão em `tpf-lider/ensaios-locais/`, excluídos do Git porque as pastas dos processos incluem material de teste. Os relatórios das séries têm os prefixos `evidencia-20261206-152744` e `evidencia-20261206-153426`. Para comparar com os parâmetros normalizados da ficha ou com a rede da aula, repetir o guião nos PCs do grupo.

### Métricas do laboratório

| Ensaio | Resultado observado |
| --- | --- |
| 11(a), cenário da Figura 4 | A falhou durante a preparação do cenário e houve reposição das cópias. No restauro, o manifesto v2 de A foi preterido pelo v17. Foram recuperados LSN 1–90, o próximo LSN foi 91 e os LSN anteriores 91–95 ficaram de fora por nunca terem sido selados. |
| 11(b), α = 0 | Ocupação em A/B/C/D de 73,58% / 35,78% / 57,62% / 67,44%. Desvio-padrão de 14,3549 pontos percentuais. 18 chunks abaixo de R. |
| 11(b), α = 1 | Ocupação de 73,58% / 39,37% / 57,62% / 65,51%. Desvio-padrão de 12,6725 p.p. 16 chunks abaixo de R. |
| 11(b), α = 2 | Ocupação de 73,58% / 35,78% / 57,62% / 67,44%. Desvio-padrão de 14,3549 p.p. 16 chunks abaixo de R. |
| 11(c), A/B/C | Da falha a MORTA: 1861/1890/1966 ms. De MORTA ao primeiro REPARACAO: 80/162/8 ms. Do primeiro envio ao último ACK: 26/11/14 ms. Uma cópia reparada e uma cópia em excesso removida em cada execução. |
| 11(d) | Convergência para R=2, 4 e 3 em 234, 321 e 115 ms. E recebeu 9 de 16 chunks novos, ou 56,25%. |
| 11(e) | Processo do líder terminado durante a rajada. Dos 100 registos aceites, recuperaram-se 96. Os quatro LSN em falta (97–100) estavam no chunk aberto. |
| 11(e), manifesto antigo | A regressou com v2, o líder escolheu v31. Dos 100 registos aceites, recuperaram-se 96. Nenhum registo DURAVEL se perdeu. |
| 11(f) | INTEGRIDADE detetou o byte alterado em B e os binários trocados em C. INVENTARIO_AUSENTE detetou binários apagados em D. A recuperação devolveu os 90 LSN duráveis e o analisador encontrou zero ocorrências de texto em claro. |

### Cenários de falha

A coluna de cópias refere-se ao chunk já selado acompanhado no cenário. Um travessão indica uma métrica inaplicável ou que não foi medida, nunca um zero.

| Cenário | Escritas aceites durante a falha | Cópias mínimas | Registos perdidos | Deteção | Reposição |
| --- | ---: | ---: | --- | --- | --- |
| 11(a), falha de A e restauro | 0 durante a ausência de A | 2 | 5 abertos na perda do líder | Heartbeat e comparação de manifestos no arranque | Automática para os duráveis |
| 11(c), A/B/C | 287 em cada execução | 2 | 0 | MORTA após 1861/1890/1966 ms | Automática |
| 11(e) | 100 até à paragem | — | 4 abertos | Processo terminado e arranque com pasta nova | 96 restituídos |
| 11(e), variante antiga | 100 até à paragem | — | 4 abertos | v2 ignorado na recolha de manifesto | 96 restituídos |
| 11(f) | 0 durante a adulteração | — | 0 duráveis | FETCH ou inventário na leitura/recuperação | Automática quando restam fontes válidas |
| Falha 1 | 200 locais | — | — | 4 STORE recusados por QUOTA no relatório | A quota física da réplica impediu a escrita em excesso |
| Falha 2 | — | — | — | ID em claro divergiu do SHA-256 do binário no teste unitário | — |
| Falha 3 | 8 locais | 0 em disco no destino | — | ACK registado e ausência do binário no destino | O falso ACK isolado não atingiu W_MIN |
| Falha 4 | 0 durante o silêncio | 3 a contar SUSPEITA | 0 | A mesma pausa produziu REPARACAO só com a falha ativa | Ocorreu STORE prematuro nesta variante |
| Falha 5 | 95 antes do restauro | — | 90 duráveis e 5 abertos | v1 vazio aceite antes de versões mais novas | 0 LSN recuperados nesta variante |
| Falha 6 | — | — | — | O nonce foi zero nos dois chunks do teste. O salt manteve-se distinto | — |

**Para a apresentação:** falta confirmar a conectividade das duas máquinas extra na rede da sala e repetir o guião em três PCs com o Discord. Os resultados acima medem a execução local, não a latência entre esses computadores.

## Entrega no GitHub

O desenvolvimento usa a branch `epico-2-sprint-4`. O [guia do repositório](../../Readme.md) descreve a sincronização com `git fetch upstream` e a integração de `upstream/master` na `master`. Depois de implementar e validar a ficha, fazer commit nesta branch, publicá-la no fork e abrir o Pull Request para avaliação, com `master` do repositório do docente como base.
