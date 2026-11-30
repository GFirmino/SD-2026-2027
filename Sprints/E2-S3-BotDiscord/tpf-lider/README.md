# tpf-lider - Sprint E2-03

Java 17+, Maven, JDA e Java-WebSocket. Continua o E2-02 (registo durável, chunks com padding, HKDF-SHA256 e AES-256-GCM) e acrescenta o pedido na [ficha E2-03](https://github.com/cunhaestgv/SD-2026-2027/issues/22): hub pub/sub sobre WebSocket, registo e autenticação de réplicas com Ed25519, heartbeats, colocação por rendezvous hashing ponderado e escrita replicada com catálogo. A réplica é o projeto [`../tpf-replica`](../tpf-replica).

Fora do âmbito deste sprint: manifesto cifrado, reconciliação, `DELETE`, desafios de posse, `FETCH`, recuperação a partir das réplicas e `ArquivoCheck`. `/config` e `/recuperar` mantêm a resposta provisória.

## Configuração e arranque

1. Abrir o `pom.xml` deste projeto no IntelliJ e carregar as dependências Maven.
2. Copiar `config/LeaderBot.run.xml.example` para `.run/LeaderBot Config.run.xml`.
3. Preencher na cópia local `DISCORD_TOKEN` e `DISCORD_GUILD_ID`. O segundo é o ID do servidor, não o ID da aplicação ou do bot.
4. Usar **LeaderBot Config**, com `tpf.LeaderBot` e a pasta de trabalho na raiz deste projeto.

O bot deve estar instalado com os scopes `bot` e `applications.commands`. Ativar **Message Content Intent** no Developer Portal. Os intents são `GUILD_MESSAGES` e `MESSAGE_CONTENT`. Apenas o servidor configurado é tratado; os comandos são registados nesse servidor, não globalmente.

Em alternativa, definir as duas variáveis no ambiente e executar `tpf.LeaderBot` com as dependências no classpath. Java não carrega `.env` automaticamente. Os testes locais não precisam de credenciais.

No Git fica apenas o XML de exemplo com placeholders. A configuração real em `.run/`, os ficheiros do IDE, a chave e os dados locais estão excluídos pelo `.gitignore`.

## Parâmetros da JVM

| Propriedade | Valor por omissão | Significado |
|---|---|---|
| `tpf.chunkMaxBytes` | 65536 | Limite do corpo binário, incluindo o cabeçalho de 12 bytes, antes do padding |
| `tpf.padBytes` | 4096 | Alinhamento do conteúdo antes da cifra |
| `tpf.selagemMs` | 5000 | Prazo desde o primeiro registo do chunk |
| `tpf.dataDir` | `dados-lider` | Pasta dos dados locais, relativa à pasta de trabalho |

Exemplo: `-Dtpf.chunkMaxBytes=65536 -Dtpf.padBytes=4096 -Dtpf.selagemMs=5000`. Os três limites têm de ser positivos. Estas propriedades não implementam o comando `/config`, que permanece provisório.

Parâmetros do E2-03 (classe `Wire`):

| Propriedade | Constante | Valor por omissão |
|---|---|---|
| `tpf.porto` | `PORTO` | 8765 |
| `tpf.periodoHbMs` | `PERIODO_HB_MS` | 2000 |
| `tpf.suspeitaMs` | `SUSPEITA_MS` | 6000 (3 heartbeats em falta) |
| `tpf.mortaMs` | `MORTA_MS` | 10000 (5 heartbeats em falta) |
| `tpf.tokenValidadeMs` | `TOKEN_VALIDADE_MS` | 600000 (10 min) |
| `tpf.r` | `R` | 3 |
| `tpf.wMin` | `W_MIN` | 2 |
| `tpf.ackTimeoutMs` | `ACK_TIMEOUT_MS` | 4000 |
| `tpf.maxRondas` | `MAX_RONDAS` | 3 |
| `tpf.margemBytes` | `MARGEM_BYTES` | 65536 |
| `tpf.alfa` | `ALFA` | 1.0 |
| `tpf.backoffMinMs` / `tpf.backoffMaxMs` | `BACKOFF_MIN_MS` / `BACKOFF_MAX_MS` | 1000 / 30000 |

A maioria não é uma constante: `Catalog.acksNecessarios` calcula `max(W_MIN, ⌊R/2⌋+1)`, que dá 2 com R = 3 e 3 com R = 5.

## Entradas e comandos

| Entrada | Comportamento |
|---|---|
| `/registar texto:Olá` | Grava e confirma o LSN atribuído |
| Mensagem de uma pessoa em `#arquivo` | Usa o mesmo método de escrita; mostra o LSN na consola |
| `/rajada n:500 intervaloms:0` | Gera 500 registos sintéticos; exige `admin-arquivo` |
| `/replica-token` | Gera um token de uso único válido 10 min; resposta efémera; exige `admin-arquivo` |
| `/replica-remover id:r1` | Revoga a chave (remove de `replicas.txt`), desliga a réplica e exclui-a da colocação; exige `admin-arquivo` |
| `/estado` | Por réplica: estado, `usados/quota` e chunks no catálogo. Totais de SELADO, DURAVEL e subreplicados |
| `/config r`, `/recuperar` | Respostas provisórias e validação da Sprint 1 |
| `/comandos-lider`, `/comandos-admin` | Ajuda; a segunda exige `admin-arquivo` |

`#arquivo` é o canal de texto com esse nome exato no servidor configurado. Ignoram-se bots, webhooks, mensagens privadas, threads e outros canais. Só se guarda texto, incluindo texto vazio de mensagens sem conteúdo textual; anexos ficam fora deste sprint. Guardam-se os IDs do autor e do canal, independentes de mudanças de nome.

Os comandos administrativos exigem o papel, mesmo que o utilizador tenha outras permissões de administrador. A rajada usa `LeaderStore.registar`, com um índice e 256 caracteres de carga por texto para que 500 registos ultrapassem o limite de tamanho. O intervalo é aplicado entre registos. Não publica 500 mensagens no Discord.

Os comandos de escrita fazem `deferReply` para reconhecer a interação dentro do prazo do Discord. Isso não confirma um LSN. A resposta final com LSN só é emitida depois de `registar` devolver, após `FileChannel.force(true)`. A rajada corre num executor próprio; as mensagens normais não esperam pelos seus intervalos.

## Lançar réplicas

1. No Discord, `/replica-token` (com o papel `admin-arquivo`). A resposta só é visível para quem executou o comando.
2. Passar o token a quem vai arrancar a réplica e, na pasta onde a réplica vai guardar os dados:

```text
cd tpf-replica
mvn -q package
java -cp target/classes tpf.ReplicaService r1 ws://localhost:8765 8388608 <token>
```

3. Para N réplicas, repetir com ids e tokens diferentes, cada uma no seu terminal. Cada réplica cria `dados-<id>/` e `eventos-<id>.txt` na pasta de trabalho, por isso várias réplicas podem correr na mesma pasta.
4. Nos arranques seguintes o token já não é preciso: `java -cp target/classes tpf.ReplicaService r1 ws://localhost:8765 8388608`.

Exemplo com as quotas da experiência 5 (8, 2, 4 e 6 MB):

```text
java -cp target/classes tpf.ReplicaService r1 ws://localhost:8765 8388608 <token1>
java -cp target/classes tpf.ReplicaService r2 ws://localhost:8765 2097152 <token2>
java -cp target/classes tpf.ReplicaService r3 ws://localhost:8765 4194304 <token3>
java -cp target/classes tpf.ReplicaService r4 ws://localhost:8765 6291456 <token4>
```

Falhas introduzidas de propósito (experiências 8 e 9), na réplica: `-Dtpf.falhaAck=hash` envia ACK com um hash errado; `-Dtpf.falhaAck=id:r2` envia ACK com o id de outra réplica.

## Protocolo do hub

Mensagens de texto, campos separados por `;`, binários em Base64. Classe `Mensagens`.

| Mensagem | Sentido | Quando |
|---|---|---|
| `OLA;<id>;<chavePublicaB64>;<token>` | réplica → hub | 1.º registo |
| `OLA;<id>` | réplica → hub | ligações seguintes |
| `DESAFIO;<nonceB64>` | hub → réplica | resposta ao OLA; nonce de 32 bytes `SecureRandom`, novo em cada ligação |
| `PROVA;<id>;<assinaturaB64>` | réplica → hub | assinatura Ed25519 de `"tpf-registo|" + id + "|" + nonceB64` (UTF-8) |
| `SUB;<topico>` | réplica → hub | só `tpf-r-<o seu id>` e `tpf-ctl` |
| `PUB;tpf-lider;HB;<id>;<usados>;<quota>` | réplica → líder | a cada `PERIODO_HB_MS` |
| `PUB;tpf-lider;INVENTARIO;<id>;<chunkId1>,<chunkId2>,...` | réplica → líder | depois de cada ligação |
| `STORE;<chunkId>;<hdrB64>;<binB64>` | líder → `tpf-r-<id>` | um por réplica escolhida |
| `PUB;tpf-lider;ACK;<id>;<chunkId>;<sha256>` | réplica → líder | só depois de gravar `.bin` e `.hdr` |

| Tópico | Quem publica | Quem subscreve |
|---|---|---|
| `tpf-r-<id>` | líder | só a réplica `<id>` |
| `tpf-ctl` | líder | todas as réplicas (usado a partir do próximo sprint) |
| `tpf-lider` | réplicas | líder, em processo, sem rede |

As chaves Ed25519 usam só o JDK: `KeyPairGenerator`, `Signature` e `KeyFactory` com `"Ed25519"`, `X509EncodedKeySpec` para a pública e `PKCS8EncodedKeySpec` para a privada.

### Estados de uma ligação no hub

```text
NOVA --OLA válido / DESAFIO--> DESAFIADA --PROVA válida--> AUTENTICADA
  qualquer outra mensagem, PROVA inválida, SUB/PUB não permitidos --> ERRO e desliga
```

- **OLA no 1.º registo:** o token tem de existir (gerado por `/replica-token`) e ter menos de 10 min. Ainda não é consumido. Um id já registado com outra chave é recusado.
- **OLA seguinte:** o id tem de estar em `replicas.txt`; a chave usada para verificar a prova é a de `replicas.txt`.
- **PROVA:** o id tem de ser o do OLA e a assinatura é verificada com o nonce guardado nesta ligação. O nonce é descartado depois da tentativa. Só depois de uma PROVA válida o token é consumido (`tokens.remove`) e a réplica é gravada em `replicas.txt` (temporário + `ATOMIC_MOVE`).
- **AUTENTICADA:** `SUB` só em `tpf-r-<id>` e `tpf-ctl`; `PUB` só em `tpf-lider`. As mensagens `PUB;tpf-lider;...` são entregues ao líder com o id autenticado da ligação, não com o id escrito na mensagem.
- `publish(topico, mensagem)` envia só às ligações que subscreveram esse tópico.

## Réplicas, colocação e escrita replicada

**Registo de réplicas (`ReplicaRegistry`, `HeartbeatMonitor`).** Cada réplica tem estado (VIVA, SUSPEITA, MORTA), quota e usados do último HB, reservados e o instante do último HB. Livre efetivo: `quota − usados − reservados`. O temporizador `estado-replicas` chama `atualizarEstados` a cada `PERIODO_HB_MS/2`: sem HB há `SUSPEITA_MS` passa a SUSPEITA, há `MORTA_MS` passa a MORTA. Um HB volta a pôr a réplica VIVA. Cada transição regista `ESTADO <id> <antigo> -> <novo>`.

**Colocação (`Placement`).** Candidatas: réplicas que não estão MORTA, não excluídas, com `livre >= tamanho + MARGEM_BYTES`. Pontuação `livre^ALFA / -ln(u)`, com `u = (v + 0.5) / 2^53` e `v` os primeiros 53 bits de `SHA-256(chunkId + "|" + replicaId)`. Ficam as `count` maiores. Para o mesmo chunk e o mesmo estado a escolha é sempre a mesma.

**`reserveAndChoose`** constrói as candidatas, chama `Placement.choose` e soma `tamanho` às reservas das escolhidas, tudo dentro do monitor do `ReplicaRegistry`. Um ACK válido chama `confirmarReserva` (passa de reservados para usados); o timeout chama `libertar`.

**Caminho de escrita (`EscritaReplicada`).** Quando o `LeaderStore` sela um chunk:

1. o chunk entra no catálogo com estado SELADO;
2. `reserveAndChoose(chunkId, tamanho, R, {})`; se devolver menos de R regista `SUBREPLICADO <chunkId> <n>/<R>` e envia às disponíveis;
3. publica `STORE` em `tpf-r-<id>` de cada escolhida;
4. um ACK só é aceite se o hash for o chunkId, o `<id>` for o id autenticado da ligação e essa réplica tiver recebido o STORE deste chunk. Caso contrário: `ACK-REJEITADO <chunkId> <id> <motivo>`;
5. passa a DURAVEL quando as cópias confirmadas atingem `max(W_MIN, ⌊R/2⌋+1)`;
6. ao fim de `ACK_TIMEOUT_MS` com menos de R cópias, liberta as reservas pendentes e faz nova ronda com `reserveAndChoose(chunkId, tamanho, R − confirmadas, tentadas)`, excluindo todas as réplicas já tentadas, até R cópias ou `MAX_RONDAS`. Continua mesmo depois de DURAVEL.

No arranque do líder, os chunks em `selados/` que ainda não estão no catálogo entram neste caminho.

**Catálogo (`Catalog`).** `catalogo.txt`, uma linha por chunk, reescrito atomicamente a cada alteração e carregado no arranque:

```text
chunkId;lsnDe;lsnAte;tamanho;replicas;estado
```

`replicas` são as réplicas com cópia confirmada, separadas por vírgulas. Estados: SELADO e DURAVEL. Subreplicado (menos de R cópias) não é um estado: um chunk pode estar DURAVEL e subreplicado.

Eventos do E2-03 em `eventos-lider.txt`: `TOKEN`, `REGISTADA`, `AUTENTICADA`, `DESLIGADA`, `REMOVIDA`, `ESTADO`, `INVENTARIO`, `STORE <chunkId> -> <id>`, `ACK <chunkId> <id>`, `ACK-REJEITADO <chunkId> <id> <motivo>`, `DURAVEL <chunkId>`, `SUBREPLICADO <chunkId> <n>/<R>`, `RONDA <chunkId> <k>`, `ERRO`.

As réplicas guardam apenas `.bin` (cifrado) e `.hdr` (versão, salt e nonce). Nunca recebem a master key, o catálogo nem registos em claro.

## Threads e sincronização

| Thread | Origem | O que faz |
|---|---|---|
| Eventos JDA | Discord | comandos e mensagens de `#arquivo` |
| `writes`, rajada | executores do E2-02 | `LeaderStore.registar` |
| `selagem-chunk` | temporizador do E2-02 | selagem por prazo |
| WebSocket (`WebSocketWorker`) | Java-WebSocket | `onOpen/onMessage/onClose` do hub: OLA, PROVA, SUB, HB, ACK |
| `estado-replicas` | temporizador de heartbeat | `ReplicaRegistry.atualizarEstados` |
| `escrita-replicada` | executor do caminho de escrita | rondas, STORE, ACK e `ACK_TIMEOUT_MS` |

| Estrutura partilhada | Usada por | Sincronização |
|---|---|---|
| `LeaderStore` (WAL, chunk aberto, lista de selados) | JDA, `writes`, rajada, `selagem-chunk` | monitor do `LeaderStore` (métodos `synchronized`) |
| `ReplicaRegistry` | WebSocket (HB), `estado-replicas`, `escrita-replicada`, JDA (`/estado`, `/replica-remover`) | monitor do `ReplicaRegistry`; `reserveAndChoose` escolhe e reserva numa única secção |
| `Catalog` | `escrita-replicada`, JDA (`/estado`) | monitor do `Catalog`; cada alteração reescreve o ficheiro dentro do monitor |
| Sessões do hub | WebSocket | `ConcurrentHashMap` e `synchronized (sessao)` por ligação |
| `tokens` | JDA (`/replica-token`), WebSocket (OLA/PROVA) | `ConcurrentHashMap`; o consumo é `tokens.remove`, atómico, por isso um token só regista uma réplica |
| `chaves` / `replicas.txt` | WebSocket (PROVA), JDA (`/replica-remover`) | `ConcurrentHashMap` e escrita do ficheiro no monitor do hub |
| `subscricoes` | WebSocket, `escrita-replicada` (`publish`) | `ConcurrentHashMap` com conjuntos concorrentes |
| Escritas em curso (`ativas`, `enviados`) | só `escrita-replicada` | confinadas a uma thread: o selo e os ACK são enfileirados nesse executor |

O `LeaderStore` chama o caminho de escrita dentro do seu monitor, mas só enfileira no executor `escrita-replicada`; nunca espera pelo hub nem pelas réplicas com o monitor do `LeaderStore` ocupado. Não há ordem de locks em ciclo: o executor de escrita pode pedir o monitor do `ReplicaRegistry` e depois o do `Catalog`, e nenhum deles chama de volta o outro.

## Questões de reflexão

**1. Porque é que o token é necessário, se a réplica já se autentica com Ed25519? E se for intercetado?**
O Ed25519 prova que quem liga tem a chave privada da chave pública que apresenta, mas não diz se essa chave deve ser aceite. No 1.º registo qualquer pessoa pode gerar um par e apresentar-se. O token é a autorização do administrador: só quem o recebeu por fora do sistema pode registar uma réplica nova. Depois disso a chave fica em `replicas.txt` e o token deixa de ser preciso. Se for intercetado dentro dos 10 min, quem o tiver pode registar uma réplica sua (com a sua chave) antes da legítima, e esta é recusada porque o token já foi usado. O dano fica limitado a uma réplica, que só guarda bytes cifrados, e o administrador pode removê-la com `/replica-remover`. Por isso o token é de uso único, expira, nunca circula pelo hub antes do OLA e a resposta é efémera.

**2. Porque é que a réplica assina o id e um prefixo juntamente com o nonce?**
O nonce torna cada prova válida só para aquela ligação (não se pode repetir uma PROVA antiga). O id liga a assinatura à identidade que está a ser autenticada: uma assinatura feita pela r1 não serve para se apresentar como r2. O prefixo `tpf-registo|` separa o contexto: a mesma chave não pode ser levada a assinar algo que depois sirva como prova de registo noutro protocolo, nem o contrário.

**3. Porque é que a escolha e a reserva têm de acontecer na mesma secção sincronizada?**
Se forem separadas, duas threads podem ver o mesmo espaço livre antes de alguma reservar. Exemplo: r1 tem 100 KB livres, dois chunks de 60 KB são selados ao mesmo tempo. A thread A escolhe r1 (100 ≥ 60), a thread B escolhe r1 (ainda 100 ≥ 60), depois as duas reservam: r1 fica com 120 KB reservados para 100 KB livres e um dos STORE vai ser recusado por QUOTA. Com a escolha e a reserva juntas, B já vê 40 KB livres e escolhe outra réplica. O teste `ReplicaRegistryTest.reservaAtomicaNaoUltrapassaOEspacoLivre` verifica isto.

**4. Porque é que a durabilidade exige W_MIN e também a maioria de R? O que muda com R = 5? W = 1? Exigir R?**
A maioria garante que mais de metade das cópias pedidas existem; o mínimo absoluto impede que, com R pequeno, a maioria seja só uma cópia (com R = 1 ou 2 a maioria é 1). Com R = 3 são precisos 2 ACK; com R = 5 são 3 (a maioria passa a ser maior que W_MIN). Com W = 1 um chunk seria "durável" com uma única cópia: perder essa réplica perde o chunk. Exigir R confirmações daria a maior garantia, mas uma réplica lenta ou em baixo bloquearia todos os chunks; por isso fica DURAVEL com o quórum e continua a tentar até R cópias em segundo plano.

**5. Porque é que aqui não há o problema de consistência por quórum?**
Os chunks são imutáveis e identificados pelo SHA-256 do conteúdo: nunca há duas versões do mesmo chunkId, e qualquer cópia pode ser verificada pelo nome. Só existe um escritor, o líder, por isso não há escritas concorrentes a ordenar. A maioria aqui serve só para durabilidade (quantas cópias existem), não para escolher a versão mais recente.

**6. Qual é o efeito de α? Com α = 0 o espaço livre ainda influencia?**
α controla o peso do espaço livre. Com α = 1 a probabilidade de ser a primeira escolha é proporcional ao espaço livre; com α = 2 favorece ainda mais as réplicas grandes; com α = 0 a pontuação é `1/-ln(u)` e a escolha é uniforme. Mesmo com α = 0 o espaço livre conta através do filtro `livre >= tamanho + MARGEM_BYTES`: uma réplica sem espaço nunca é escolhida. Resultados medidos com 10 000 chunkId e quotas 8/2/4/6 MB (`PlacementTest`):

| α | 8 MB | 6 MB | 4 MB | 2 MB |
|---|---|---|---|---|
| 0 | 24,7 % | 24,9 % | 24,7 % | 25,6 % |
| 1 | 39,7 % | 30,0 % | 19,9 % | 10,4 % |
| 2 | 53,5 % | 29,9 % | 13,1 % | 3,6 % |

**7. Porque é que a réplica só pode enviar ACK depois de gravar com ATOMIC_MOVE?**
O ACK é uma promessa de que a cópia existe. Se fosse enviado antes, o líder podia marcar o chunk DURAVEL e a réplica falhar a seguir, ficando sem a cópia. O `ATOMIC_MOVE` garante que o ficheiro com o nome do chunk está completo: depois de uma falha a meio existe o ficheiro inteiro ou não existe nenhum, nunca um `.bin` parcial com o nome certo. O `.hdr` é movido antes do `.bin`, para um `.bin` visível ter sempre o seu cabeçalho.

**8. Porque é que o líder usa o id autenticado da ligação, e não o `<id>` escrito no ACK?**
O texto da mensagem é escolhido pela réplica; o id da ligação foi provado com a assinatura Ed25519. Se o líder confiasse no `<id>` do ACK, uma réplica podia confirmar cópias em nome de outra (experiência 9) e o catálogo diria que o chunk está numa réplica que nunca o recebeu. Por isso o hub entrega cada `PUB;tpf-lider` com o id da ligação, e um ACK com outro id é rejeitado.

## Escrita e concorrência (E2-02)

`LeaderBot` cria uma única instância de `LeaderStore`, partilhada pelos dois handlers. O método sincronizado `registar(autor, canal, texto)` atribui o LSN, escreve a linha completa, faz `force(true)`, atualiza o LSN em memória, regista o evento e acrescenta o registo ao chunk aberto.

O temporizador usa o mesmo monitor. É agendado no primeiro registo, não é adiado pelos seguintes e identifica o chunk a que pertence; um callback antigo não pode selar um chunk novo. O registo que faz atingir ou ultrapassar o limite fica nesse chunk, que é imediatamente selado. O próximo abre um novo chunk. Um chunk selado rejeita alterações e `Sealed` conserva cópias defensivas dos seus dados.

Uma falha depois da escrita durável pode impedir a confirmação ao Discord. Não se apaga a linha nem se reutiliza o LSN. Depois de uma falha de escrita/selagem, a instância recusa novas escritas até reiniciar. Não há reenvio automático ou garantia de exatamente uma vez perante uma repetição manual.

A lock local `lider.lock` impede duas instâncias de escrever na mesma pasta. Não é eleição de líder nem coordenação distribuída.

## Ficheiros locais

Dentro de `dados-lider/`:

```text
master.key
lider.lock
registos.log
eventos-lider.txt
selados/<chunkId>.bin
selados/<chunkId>.hdr
replicas.txt        (id;chavePublicaB64)
catalogo.txt        (chunkId;lsnDe;lsnAte;tamanho;replicas;estado)
```

`master.key` contém 32 bytes de `SecureRandom`. O ficheiro é criado com acesso privado e fica com leitura de dados apenas para o dono: modo 0400 em POSIX ou ACL do dono em Windows. Em Windows mantêm-se direitos do dono para gerir a ACL e remover o ficheiro. A chave e as DEK não são incluídas no `.hdr`. Uma chave existente com outro tamanho impede o arranque; se houver chunks e faltar a chave, o arranque também é recusado.

`registos.log` usa UTF-8 e uma linha por registo:

```text
lsn;instante;autor;canal;textoBase64
```

`instante` é um long em milissegundos Unix; autor e canal são IDs Discord. Só o texto é Base64, preservando quebras de linha, ponto e vírgula e Unicode. **Base64 não é cifra**: o WAL local permite ler o texto. A cifra pedida neste sprint protege os chunks em `.bin`.

`eventos-lider.txt` usa `instante;evento;detalhe`:

```text
<ms>;REGISTO;lsn=1
<ms>;SELADO;chunkId=<sha256>;de=1;ate=200;tamanho=<bytes-bin>;paddingBytes=<bytes-antes-da-cifra>
```

O intervalo é inclusivo. Os temporários de selagem terminam em `.tmp`; são escritos com `force(true)` e movidos atomicamente. O `.hdr` é publicado antes do `.bin`, de modo que um binário visível já tenha o seu cabeçalho no destino. Não se introduz um manifesto.

## Formato binário do chunk

Inteiros em **big-endian**, como `DataOutputStream`:

| Campo | Tamanho |
|---|---|
| Magic `0x54504631` (`TPF1`) | 4 bytes |
| Número de registos | 4 bytes |
| Comprimento útil total, incluindo estes 12 bytes | 4 bytes |
| Registos por ordem de LSN | Variável |
| Padding de zeros | Até ao próximo múltiplo de `PAD_BYTES` |

Cada registo contém `lsn` e `instante` como dois longs de 8 bytes, seguidos das strings `autor`, `canal` e `texto`. Cada string tem um comprimento de 4 bytes e os respetivos bytes UTF-8. Não se usa `writeUTF`, que tem outro formato e limite. `Chunk.read` valida os comprimentos e a sequência, reconstrói os registos e ignora o padding depois do comprimento útil.

## HKDF, AES-GCM e .hdr

Cada chunk usa salt de 32 bytes e nonce de 12 bytes novos:

```text
PRK = HMAC-SHA256(chave=salt, dados=master.key)
DEK = HMAC-SHA256(chave=PRK, dados=UTF8("tpf-chunk-v1") || 0x01)
```

São 32 bytes de DEK, o primeiro bloco de expansão HKDF. A transformação é `AES/GCM/NoPadding`, chave de 256 bits e tag de 128 bits. O AAD é fornecido antes da cifra:

```text
UTF8("tpf-v1") || int32-big-endian(1) || salt[32] || nonce[12]
```

O `.bin` contém o ciphertext e a tag. O seu nome é o SHA-256 desses bytes em hexadecimal minúsculo. O `.hdr` correspondente tem uma linha UTF-8:

```text
1;<salt em Base64 padrão>;<nonce em Base64 padrão>
```

A versão é o inteiro decimal 1; os dois arrays são Base64. O `.hdr` partilha o ID do `.bin`, não é nomeado pelo hash do próprio cabeçalho. Salt e nonce são públicos; não permitem derivar a DEK sem a MK.

`ChunkCrypto.open` verifica por ordem: hash contra ID, versão, autenticação GCM. Alterar o ciphertext e renomear o ficheiro com o novo hash também falha na autenticação. Outra chave, salt ou nonce igualmente impedem a abertura.

**Tamanho e tag:** o conteúdo antes da cifra é múltiplo de `PAD_BYTES`. O `.bin` tem mais 16 bytes da tag: 4096 -> 4112, por exemplo. A verificação é `(tamanhoBin - 16) % PAD_BYTES == 0`. Segue-se a ordem explícita da ficha, padding antes de GCM. Exigir simultaneamente que plaintext e ciphertext com tag sejam múltiplos de 4096 seria incompatível com esse formato. Não são acrescentados bytes não autenticados para disfarçar a diferença.

## Reinício e fecho

O arranque valida `registos.log` e continua no último LSN mais um. Uma cauda sem newline é truncada até à última linha completa; linhas completas inválidas ou LSN repetidos/em falta impedem o arranque, sem os saltar silenciosamente.

Para conservar os registos duráveis ainda não selados, o líder abre os `.bin` locais, verifica-os contra o log e repõe apenas o que ainda não está coberto. Não reescreve chunks existentes. É reposição local do WAL, não `/recuperar`, catálogo ou recuperação por réplicas. Chave errada ou chunk local corrompido impedem este arranque.

O fecho normal interrompe a rajada, termina as escritas pendentes e sela o chunk aberto. Num fim abrupto, os registos confirmados continuam no WAL e são repostos no arranque seguinte.

## Compilar e testar

```text
mvn test
mvn package
```

JUnit e Mockito são dependências apenas de teste; a cifra e as assinaturas usam o JDK. Os testes usam pastas temporárias e eventos JDA simulados, com armazenamento real, sem token nem mensagens externas.

Testes do E2-03: `PubSubHubTest` (prova com outra chave, outro id ou nonce antigo é recusada), `PlacementTest` (determinismo, filtros e distribuição da experiência 5), `ReplicaRegistryTest` (estados por heartbeat e reserva atómica com 8 threads) e `CatalogTest` (maioria e W_MIN, DURAVEL, reinício).

Cobertura do E2-02: vetor HKDF do RFC 5869, round-trip, formato binário, alterações de ciphertext em memória/no disco, salt/nonce/versão/chave, hash/padding, imutabilidade, confirmação após escrita, reinício normal/abrupto, cauda parcial/corrupção, concorrência, tamanho/prazo real de 5 s, 500 registos, permissões da chave, exclusão de duas instâncias, filtros do arquivo e autorização da rajada.

Referências: [RFC 5869](https://www.rfc-editor.org/rfc/rfc5869), [Cipher no JDK 17](https://docs.oracle.com/en/java/javase/17/docs/api/java.base/javax/crypto/Cipher.html) e [FileChannel.force](https://docs.oracle.com/en/java/javase/17/docs/api/java.base/java/nio/channels/FileChannel.html#force(boolean)).
