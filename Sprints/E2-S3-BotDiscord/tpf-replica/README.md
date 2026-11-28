# tpf-replica - Sprint E2-03

Réplica voluntária do líder ([`../tpf-lider`](../tpf-lider)). Java 17+, só JDK: `java.net.http.WebSocket` para a ligação ao hub e `java.security` (Ed25519) para a autenticação.

## Arranque

```text
mvn -q package
java -cp target/classes tpf.ReplicaService <id> <url> <quotaBytes> [token]
```

- `id`: letras, dígitos, `-` ou `_` (ex.: `r1`).
- `url`: endereço do hub, ex.: `ws://localhost:8765`.
- `quotaBytes`: espaço máximo para `.bin`.
- `token`: só no 1.º registo, gerado com `/replica-token`.

Na pasta de trabalho ficam `dados-<id>/` e `eventos-<id>.txt`; várias réplicas podem correr na mesma pasta com ids diferentes.

## Ficheiros

```text
dados-<id>/chave-privada.pk8    PKCS#8, só o dono lê/escreve
dados-<id>/chave-publica.x509   X.509
dados-<id>/registada            criado depois do 1.º registo aceite
dados-<id>/<chunkId>.bin        bytes cifrados (nome = SHA-256 do conteúdo)
dados-<id>/<chunkId>.hdr        versão;salt;nonce
eventos-<id>.txt                instante;EVENTO;detalhe
```

Eventos: `LIGADO`, `DESLIGADO`, `RELIGAR <ms>`, `STORE`, `QUOTA`, `ERRO`.

## Funcionamento

1. Lê ou cria o par Ed25519 e calcula `usados` somando os `.bin`.
2. Liga ao hub e envia `OLA;<id>;<chavePublicaB64>;<token>` no 1.º registo, `OLA;<id>` nos seguintes.
3. Ao `DESAFIO;<nonceB64>` responde `PROVA;<id>;<assinatura>` de `"tpf-registo|" + id + "|" + nonceB64`, subscreve `tpf-r-<id>` e `tpf-ctl` e publica `INVENTARIO`.
4. Publica `PUB;tpf-lider;HB;<id>;<usados>;<quota>` a cada `PERIODO_HB_MS`.
5. Se a ligação falha ou cai, volta a tentar com backoff exponencial de 1 s até 30 s; volta a 1 s depois de uma ligação bem-sucedida.
6. `STORE;<chunkId>;<hdrB64>;<binB64>`:
   - se o chunk já existe, responde ACK sem reescrever;
   - se `usados + tamanho > quota`, recusa e regista `QUOTA`;
   - se o SHA-256 do `.bin` for diferente do chunkId, recusa;
   - escreve `.hdr` e depois `.bin` (temporário + `ATOMIC_MOVE`), atualiza `usados`;
   - só depois publica `PUB;tpf-lider;ACK;<id>;<chunkId>;<sha256>`.

A réplica nunca recebe a master key, o catálogo nem registos em claro.

## Falhas de propósito (experiências)

| Propriedade | Efeito |
|---|---|
| `-Dtpf.falhaAck=hash` | ACK com hash errado (experiência 8) |
| `-Dtpf.falhaAck=id:r2` | ACK com o id de outra réplica (experiência 9) |
| `-Dtpf.periodoHbMs`, `-Dtpf.backoffMinMs`, `-Dtpf.backoffMaxMs` | iguais aos do líder |
