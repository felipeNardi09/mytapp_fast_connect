# Protocolo FAST — Demais Mensagens

> Complemento de [`mytapp_fast_connect-CONFIG-MESSAGE.md`](./mytapp_fast_connect-CONFIG-MESSAGE.md).
> Documenta as mensagens **de saída** `INIT_SERVING`, `MANAGER_START`, `MANAGER_STOP`, os
> comandos **de consulta** `STATUS`, `GET_CONFIG` e `PING` (seção 4) e as mensagens **de
> entrada** (`STATUS`, `SERVING`, `FINISH_SERVING`).
>
> Regras gerais do protocolo (valem para todas):
> - Codificação **UTF-8**.
> - Toda mensagem **de saída** termina em **`&`**.
> - Campos separados por vírgula `,`, sem espaços.
> - Mensagens de **entrada** chegam como strings cruas via notificação BLE (CCCD);
>   o app faz `removeSuffix("&")` antes de parsear.

---

## Resumo do ciclo de vida da sessão

```
CONFIG:...&            → enviado uma vez, logo após conectar (configura a torneira)
        │
        ▼
INIT_SERVING:...&      → enviado no início do pagamento (libera o serviço)
        │
        ▼  (firmware responde)
STATUS:IDLE            ← dispositivo pronto para servir
SERVING:{vol},{vazão}  ← emitido repetidamente enquanto serve
FINISH_SERVING:{vol}   ← emitido quando termina (volume final consumido)

MANAGER_START& / MANAGER_STOP&   → fluxo paralelo (cartão de gerente: sangria/limpeza/servir)
```

---

## 1. `INIT_SERVING` (saída)

Libera o dispositivo para servir após o pagamento aprovado. É a segunda mensagem de
configuração da sessão (depois do `CONFIG`).

### Formato

```
INIT_SERVING:{liquid},{foam},{foamDecayMinutes},{foamMsAfterDecay}&
```

Construção em `viewmodel/PaymentViewModel.kt`:

```kotlin
val message =
    "INIT_SERVING:${config.liquid},${config.foam},${config.foamDecayMinutes},${config.foamMsAfterDecay}&"
```

### De onde vêm os valores

Os 4 campos vêm do mesmo endpoint do `CONFIG` — `GET /devices/info/{tapId}` →
`TapInfoResponse.Open`. Em `TapSelectionViewModel.fetchDeviceInfos()`, logo após montar o
`CONFIG`, monta-se também um `ServingConfig` e guarda-se em
`TapConsumptionHolder.servingConfig`:

```kotlin
val liquid          = open.beerMl
val foam            = open.foamMs
val foamDecayMinutes = open.foamDecayMinutes
val foamMsAfterDecay = open.foamMsAfterDecay
if (liquid != null && foam != null && foamDecayMinutes != null && foamMsAfterDecay != null) {
    TapConsumptionHolder.servingConfig = ServingConfig(liquid, foam, foamDecayMinutes, foamMsAfterDecay)
}
```

| # | Campo no `INIT_SERVING` | `ServingConfig` | Origem no JSON          | Tipo  |
|---|-------------------------|-----------------|-------------------------|-------|
| 1 | `liquid`                | `liquid`        | `beer_ml`               | `Int?` |
| 2 | `foam`                  | `foam`          | `foam_ms`               | `Int?` |
| 3 | `foamDecayMinutes`      | `foamDecayMinutes` | `foam_decay_minutes` | `Int?` |
| 4 | `foamMsAfterDecay`      | `foamMsAfterDecay` | `foam_ms_after_decay`| `Int?` |

`ServingConfig` (`data/holders/TapConsumptionHolder.kt`):

```kotlin
data class ServingConfig(
    val liquid: Int,
    val foam: Int,
    val foamDecayMinutes: Int,
    val foamMsAfterDecay: Int
)
```

### Validação

- Se **qualquer** um dos 4 campos do JSON vier `null`, o `ServingConfig` **não é criado** e
  o `INIT_SERVING` não pode ser enviado (`servingConfig is null, cannot send INIT_SERVING`).
- Não há transformação de unidade — os valores vão diretos (diferente do `adjust` do CONFIG).

### Quando é enviado e resposta esperada

Enviado em `PaymentViewModel.startPayment()`, após o pagamento. O envio é **síncrono com a
resposta**: o app aguarda a primeira mensagem de retorno com timeout de **10 s**:

```kotlin
val responseDeferred = async { withTimeoutOrNull(10_000L) { bluetoothViewModel.incomingMessages.first() } }
val sent = bluetoothViewModel.sendConfigMessage(message)
val response = responseDeferred.await()
if (response == null) { /* "Falha de comunicação, se reconecte via bluetooth" */ }
if (response.startsWith("STATUS:IDLE")) { /* dispositivo pronto */ }
```

- Pré-condição: conexão BLE em estado `Connected` (senão `BluetoothDisconnected`).
- Resposta `null` (timeout) → erro de comunicação.
- Resposta `STATUS:IDLE` → dispositivo pronto para servir.

### Exemplo

`ServingConfig(liquid=300, foam=20, foamDecayMinutes=5, foamMsAfterDecay=1000)` produz:

```
INIT_SERVING:300,20,5,1000&
```

### Na biblioteca

```kotlin
val result = fc.client.sendInitServing(
    ServingParams(liquid = 300, foam = 20, foamDecayMinutes = 5, foamMsAfterDecay = 1000)
)
```

---

## 2. `MANAGER_START` / `MANAGER_STOP` (saída)

Comandos sem parâmetros usados no fluxo de **cartão de gerente** (sangria, limpeza, servir
manual). Não dependem do endpoint REST — são strings fixas.

### Formato

```
MANAGER_START&
MANAGER_STOP&
```

Definição em `viewmodel/ManagerCardViewModel.kt`:

```kotlin
private const val MANAGER_START = "MANAGER_START&"
private const val MANAGER_STOP  = "MANAGER_STOP&"
```

### Quando são enviados

- **`MANAGER_START`** — em `selectMode()`, após um cartão de gerente válido ser lido e um
  modo (`SANGRAR` / `LIMPEZA` / `SERVIR`) ser escolhido. Requer BLE `Connected`; se o envio
  falhar, mostra `"Falha ao enviar comando ao tap"`.
- **`MANAGER_STOP`** — em `stopManagerMode()`, ao encerrar o modo gerente (e, no caso de
  sangria, após salvar o volume sangrado).

Apenas cartões com papel `Gerente` ou `Master` são aceitos (`ALLOWED_ROLES`).

### Na biblioteca

```kotlin
fc.client.managerStart()   // -> SendResult
fc.client.managerStop()    // -> SendResult
```

---

## 3. Mensagens de entrada (do dispositivo → app)

Chegam por notificação BLE como strings cruas e são distribuídas pelo
`BluetoothViewModel.incomingMessages` (um `SharedFlow<String>`). Os consumidores
(`PaymentScreen`, `BeerVolumeScreen`, `ManagerCardViewModel`) fazem o parse por prefixo.

### 3.1 `STATUS:IDLE`

Dispositivo pronto / ocioso, aguardando para servir. Tipicamente a resposta ao
`INIT_SERVING`.

```kotlin
message.startsWith("STATUS:IDLE") -> { preparingToServe = true }
```

### 3.2 `SERVING:{volume},{vazão},...&`

Emitido **repetidamente** durante o serviço, reportando o progresso.

```kotlin
message.startsWith("SERVING:") -> {
    val raw = message.removePrefix("SERVING:").removeSuffix("&")
    servingVolume = viewModel.validateMaxVolumeForFast(raw)   // valida contra o máximo
    servingFinished = false
}
```

- **Campo 0** = volume servido até o momento.
- **Campo 1** = vazão (flow rate). Em `BeerVolumeScreen` é exibido como
  `"Volume: {parts[0]}\nVazão: {parts[1]}"`.
- No fluxo de gerente, `recordServingMessage()` guarda `parts[0]` como volume da sangria.

### 3.3 `FINISH_SERVING:{volume},...&`

Emitido quando o serviço termina. Carrega o **volume final consumido**.

```kotlin
// PaymentScreen
message.startsWith("FINISH_SERVING:") -> {
    val raw = message.removePrefix("FINISH_SERVING:").removeSuffix("&")
    servingVolume = viewModel.validateMaxVolumeForFast(raw)
    servingFinished = true
}

// BluetoothViewModel.onDataReceived (persistência)
if (message.trimEnd('&').startsWith("FINISH_SERVING")) {
    val volume = message.substringAfter("FINISH_SERVING:").substringBefore(",").toIntOrNull() ?: 0
    if (volume == 0) TapConsumptionHolder.isServingBlocked = true
    TapConsumptionHolder.consumptionEnd = System.currentTimeMillis()
    persistPendingConsumption(volume)        // grava o consumo
}
```

- **Campo 0** = volume final (usado para registrar o consumo / cobrança).
- `volume == 0` → marca `isServingBlocked = true` (serviço bloqueado).
- Dispara a persistência do consumo pendente e marca `consumptionEnd`.

### Qualquer outra mensagem

Em `PaymentScreen`, mensagens fora desses prefixos caem no `else` e disparam
`handleBluetoothCommunicationError()`.

### Na biblioteca

Todas as mensagens de entrada são expostas cruas pelo fluxo único:

```kotlin
fc.client.incomingMessages.collect { msg ->
    when {
        msg.startsWith("STATUS:IDLE")     -> { /* pronto */ }
        msg.startsWith("SERVING:")        -> { /* progresso: vol, vazão */ }
        msg.startsWith("FINISH_SERVING:") -> { /* fim: volume final */ }
    }
}
```

---

## 4. Comandos de consulta: `STATUS`, `GET_CONFIG` e `PING` (saída)

Três comandos sem parâmetros que perguntam à torneira como ela está. **Nenhum deles mexe na
torneira**: não alteram a configuração, não acionam o motor nem a válvula e podem ser enviados
a qualquer momento, inclusive durante uma servida.

| Pedido (app → FAST) | Resposta (FAST → app) | Para que serve |
|---------------------|-----------------------|----------------|
| `STATUS&` | `STATUS:{estado},1&` | Saber o estado atual da torneira |
| `GET_CONFIG&` | `GET_CONFIG:{9 campos}&` | Conferir a configuração que está na torneira |
| `PING&` | `PING:1&` | Testar se o enlace está vivo |

O firmware aceita os três com ou sem `:` antes do `&` (`STATUS&` ou `STATUS:&`).

### 4.1 `STATUS`

```
STATUS&            → app envia
STATUS:IDLE,1&     ← torneira responde
```

- **Campo 0** = estado da torneira (tabela abaixo).
- **Campo 1** = sempre `1` (reservado). Decida pelo estado, nunca por este campo.
- É a mesma mensagem que a torneira manda em resposta ao `INIT_SERVING` (seção 3.1). O
  `startsWith("STATUS:IDLE")` do app de referência já reconhece o formato completo
  `STATUS:IDLE,1&`.

| Estado | Significado |
|--------|-------------|
| `IDLE` | Ociosa, pronta para servir |
| `ON_WAIT_DETECT` | Servida liberada, esperando o copo |
| `ON_SERVING` | Servindo |
| `ON_FINISH_SERVING` | Encerrando a servida |
| `ON_MANAGER_SERVING` | Modo gerente (`MANAGER_START`) |
| `ON_WAIT_AUTH` | Esperando a autorização do CMS (operação online) |
| `ON_CONFIG` | Esperando o `CONFIG` |
| `ON_CENTER` | Posicionando a torneira (sensor Hall) |
| `CENTER_ERROR` | Falhou ao posicionar a torneira |
| `BOARD_INIT` | Inicializando |

**Recomendação:** consultar o `STATUS` antes do `INIT_SERVING` e só liberar a servida com
`IDLE`.

### 4.2 `GET_CONFIG`

```
GET_CONFIG&                                    → app envia
GET_CONFIG:300,200,200,8,250,120,00FF00,60,1&  ← torneira responde
```

A resposta traz os **9 primeiros campos do `CONFIG`, na mesma ordem e nas mesmas unidades**
(ver [`mytapp_fast_connect-CONFIG-MESSAGE.md`](./mytapp_fast_connect-CONFIG-MESSAGE.md)). Depois
de um `CONFIG:300,200,200,8,250,120,00FF00,60,1,0,2,0,400,0,2000&`, a resposta é a do exemplo acima.

| # | Campo | `ConfigParams` | Leitura |
|---|-------|----------------|---------|
| 1 | `volumeShown` | `volumeShown` | direto |
| 2 | `stepsForward` | `stepsForward` | direto |
| 3 | `stepsBackward` | `stepsBackward` | direto |
| 4 | `tick` | `tick` | direto |
| 5 | `adjust_ms` | `adjustSeconds` | em ms: `adjustSeconds = valor / 1000.0` |
| 6 | `cupDist` | `cupDist` | direto |
| 7 | `RRGGBB` | `ledColor` | hex maiúsculo, sem `#` |
| 8 | `clientTimeout` | `clientTimeout` | direto |
| 9 | `hall` | `useHallPositioning` | `1 → true`, `0 → false` |

- O valor é o que **está na torneira agora**. Se outro host (o hub ou a mTx) reconfigurou a
  torneira, ele difere do último `CONFIG` enviado pelo app.
- **Campo 5:** a torneira guarda o ajuste em ponto flutuante, e alguns valores voltam **1 ms
  abaixo** do enviado (ex.: `251` volta `250`). Ao comparar com o que foi enviado, aceite
  diferença de 1.
- Os campos 10–15 do `CONFIG` (`integration`, `com_mode`, `ble_group`, `liquid_ml`,
  `rfid_hex`, `foam_ms`) **não são devolvidos** pelo `GET_CONFIG`: não há como lê-los de volta.

### 4.3 `PING`

```
PING&      → app envia
PING:1&    ← torneira responde
```

- Só é respondido **sem campos**. Um `PING:1&` enviado pelo app é tratado pela torneira como a
  resposta a um ping dela e ignorado.
- Serve para confirmar o enlace depois de uma (re)conexão ou como keep-alive. Sem resposta em
  2 s, reenvie; depois de 3 tentativas, trate como falha de comunicação.

### 4.4 Quando a resposta chega ao app

A biblioteca fala com a FAST como **BLE periférico**, e a torneira só responde por esse caminho
em alguns modos de comunicação (configurados no menu da torneira, que mostra o modo em uso):

| Situação da torneira | `STATUS` / `PING` | `GET_CONFIG` |
|----------------------|-------------------|--------------|
| Firmware OLED, modo `BLE` ou `BLE+mTx` | responde | responde |
| Idem, com a integração Zig (zigpos) ativa no Bluetooth | **não responde** | responde |
| Modo `BLE-HUB` (padrão de fábrica) ou `mTx` | **não responde** | **não responde** |
| Firmware DWIN | **não responde** (ignora tudo o que chega pelo BLE periférico) | **não responde** |

**Regra prática:** se a torneira responde `STATUS:IDLE` ao `INIT_SERVING`, ela também responde
ao `STATUS` e ao `PING`, que voltam pelo mesmo caminho.

### 4.5 Cuidados no app

- As respostas chegam pelo mesmo `incomingMessages`, misturadas com `SERVING` e
  `FINISH_SERVING`. Filtre sempre pelo prefixo da resposta esperada.
- **Não envie esses comandos enquanto espera a resposta do `INIT_SERVING`.** O app de referência
  aguarda `incomingMessages.first()` (seção 1): a resposta a um `PING` ou `GET_CONFIG` seria
  tomada como a resposta do `INIT_SERVING`, e a de um `STATUS` é idêntica a ela.
- No `PaymentScreen` do app de referência, mensagem com prefixo desconhecido dispara
  `handleBluetoothCommunicationError()` (seção 3). Um `STATUS:ON_SERVING,1&`, um `GET_CONFIG:...`
  ou um `PING:1&` cairiam nesse `else`; trate esses prefixos antes de enviar os comandos nessa
  tela.

### Na biblioteca

Ainda não há método tipado no `client`; envie pela camada de transporte (`send` devolve `true`
quando a mensagem foi aceita para envio). O `incomingMessages` não guarda mensagens antigas
(`replay = 0`), então comece a escutar **antes** de enviar:

```kotlin
suspend fun consultarEstado(fc: MyTappFastConnect): String? = coroutineScope {
    val resposta = async(start = CoroutineStart.UNDISPATCHED) {
        withTimeoutOrNull(2_000L) {
            fc.client.incomingMessages.first { it.startsWith("STATUS:") }
        }
    }
    if (!fc.transport.send("STATUS&")) {
        resposta.cancel()
        return@coroutineScope null
    }
    // "STATUS:IDLE,1&" -> "IDLE"; null = sem resposta em 2 s
    resposta.await()?.removeSuffix("&")?.removePrefix("STATUS:")?.substringBefore(",")
}
```

Para os outros dois, troque o comando e o prefixo: `GET_CONFIG&` / `"GET_CONFIG:"` e
`PING&` / `"PING:"`.

---

## 5. Tabela-resumo do protocolo

| Mensagem | Direção | Parâmetros | Origem dos valores |
|----------|---------|------------|--------------------|
| `CONFIG:...&` | saída | 15 campos | `GET /devices/info/{tapId}` (ver doc do CONFIG) |
| `INIT_SERVING:...&` | saída | `liquid, foam, foamDecayMinutes, foamMsAfterDecay` | mesmo endpoint (`beer_ml`, `foam_ms`, `foam_decay_minutes`, `foam_ms_after_decay`) |
| `MANAGER_START&` | saída | — | comando fixo (cartão de gerente) |
| `MANAGER_STOP&` | saída | — | comando fixo (cartão de gerente) |
| `STATUS&` | saída | — | comando fixo (consulta o estado) |
| `GET_CONFIG&` | saída | — | comando fixo (consulta a configuração) |
| `PING&` | saída | — | comando fixo (teste do enlace) |
| `STATUS:{estado},1&` | entrada | estado | firmware (resposta ao `INIT_SERVING` e ao `STATUS`; `IDLE` = pronto para servir) |
| `GET_CONFIG:{9 campos}&` | entrada | os 9 primeiros campos do `CONFIG` | firmware (resposta ao `GET_CONFIG`) |
| `PING:1&` | entrada | — | firmware (resposta ao `PING`) |
| `SERVING:{vol},{vazão},...&` | entrada | volume, vazão | firmware (durante o serviço) |
| `FINISH_SERVING:{vol},...&` | entrada | volume final | firmware (fim do serviço) |
