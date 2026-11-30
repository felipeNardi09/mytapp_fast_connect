# MyTapp Fast Connect

Biblioteca para o protocolo **MyTapp Fast Connect** sobre BLE. Dois módulos:

| Módulo | Coordenada Maven | O que é |
| --- | --- | --- |
| `:core` | `com.mytapp.fastconnect:mytapp_fast_connect-core` | Protocolo em Kotlin/JVM puro (sem Android): `MyTappFastConnectClient`, `MessageBuilder`, `Protocol`, `ConfigParams` (+ `IntegrationMode`, `ComMode`, `BleGroup`), `ServingParams`, `Transport`, `SendResult`, `Logger`. |
| `:android` | `com.mytapp.fastconnect:mytapp_fast_connect-android` | Implementação BLE Android: `MyTappFastConnect`, `BleConnectionManager`, `BleTransport`, `BleConnectionState`, `BleDevice`, `BleConfig`, `BleAddressStore`, `PairingReceiver`, `AndroidLogger`. Depende do `core`. |

- **Versão atual:** `0.3.0`
- **minSdk:** 24
- **Distribuição:** duas opções —
  - **JitPack** (recomendado p/ consumidores): público, **sem token**.
  - **GitHub Packages**: público, mas o download de artefatos Maven **sempre exige um token** (limitação do GitHub).

---

## Opção A — Consumir via JitPack (sem token, recomendado)

O [JitPack](https://jitpack.io) compila a lib direto do repositório público e serve os artefatos **sem necessidade de token**. É o jeito mais simples para quem vai consumir.

### 1. Declare o repositório (no `settings.gradle.kts` do projeto cliente)

```kotlin
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven { url = uri("https://jitpack.io") }
    }
}
```

### 2. Adicione a dependência

```kotlin
dependencies {
    // App Android (BLE):
    implementation("com.github.felipeNardi09.mytapp_fast_connect:mytapp_fast_connect-android:0.3.0")

    // OU apenas o protocolo (Kotlin/JVM puro, sem Android):
    // implementation("com.github.felipeNardi09.mytapp_fast_connect:mytapp_fast_connect-core:0.3.0")
}
```

> Pelo JitPack o `group` é `com.github.felipeNardi09.mytapp_fast_connect` (prefixo do JitPack + repo).
> A primeira build de uma versão nova pode levar alguns minutos (o JitPack compila sob demanda).

---

## Opção B — Consumir via GitHub Packages (exige token)

O pacote é **público**, então qualquer pessoa com conta no GitHub pode consumir — não é preciso pedir acesso. Porém, o GitHub Packages **não permite download anônimo de artefatos Maven**: mesmo público, cada consumidor precisa autenticar com um **Personal Access Token (PAT) próprio** do GitHub com o escopo **`read:packages`**. Cada um usa o seu token; ninguém compartilha o do mantenedor.

### 1. Guarde as credenciais fora do projeto

Em `~/.gradle/gradle.properties` (no computador do desenvolvedor, **não** no repositório):

```properties
gpr.user=SEU_USUARIO_GITHUB
gpr.key=ghp_seuTokenComEscopo_read_packages
```

### 2. Declare o repositório (no `settings.gradle.kts` do projeto cliente)

```kotlin
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven {
            url = uri("https://maven.pkg.github.com/felipeNardi09/mytapp_fast_connect")
            credentials {
                username = providers.gradleProperty("gpr.user").orNull ?: System.getenv("GITHUB_ACTOR")
                password = providers.gradleProperty("gpr.key").orNull ?: System.getenv("GITHUB_TOKEN")
            }
        }
    }
}
```

### 3. Adicione a dependência

```kotlin
dependencies {
    // App Android:
    implementation("com.mytapp.fastconnect:mytapp_fast_connect-android:0.3.0")

    // OU apenas o protocolo (Kotlin/JVM puro, sem Android):
    // implementation("com.mytapp.fastconnect:mytapp_fast_connect-core:0.3.0")
}
```

### 4. Uso no Android

```kotlin
val fc = MyTappFastConnect.create(context)
fc.transport.startScan()
// colete fc.transport.discoveredDevices, então:
fc.transport.connect(address)
// já conectado:
val result = fc.client.sendConfig(params)
```

> ⚠️ A lib não tem UI e **não pede permissões em runtime**. O app host deve solicitar
> `BLUETOOTH_SCAN` / `BLUETOOTH_CONNECT` (API 31+) ou `ACCESS_FINE_LOCATION` (API 24–30)
> antes de escanear/conectar.

> 💡 Mantenha **uma única instância** de `MyTappFastConnect` viva no processo. O dispositivo-alvo
> normalmente aceita apenas **um** link periférico, então criar uma instância por Activity/ViewModel
> abriria GATTs concorrentes. Guarde-a no `Application` ou num singleton do host.

### 5. Configuração da conexão (`BleConfig`)

`create(context)` usa o `BleConfig` padrão, que **reproduz o comportamento do app de referência**:
MTU 512, **bonding antes de conectar**, **auto-reconexão** (1 s de espera) e **watchdog de 2 s** na
escrita do CCCD. Tudo é ajustável:

```kotlin
val fc = MyTappFastConnect.create(
    context,
    config = BleConfig(
        bondBeforeConnect = true,        // cria bond persistente antes de abrir o GATT
        pairingPin = "111111",           // auto-responde o diálogo de pareamento (PIN fixo)
        autoReconnect = true,            // reconecta sozinho após queda inesperada
        reconnectDelayMs = 1_000L,
        descriptorWriteTimeoutMs = 2_000L,
        addressStore = InMemoryAddressStore(), // troque por uma impl persistente p/ reconectar após restart
    ),
)
```

- **Pareamento com PIN fixo:** com `pairingPin` definido, um `PairingReceiver` de alta prioridade
  responde automaticamente o diálogo (apenas o variant `PAIRING_VARIANT_PIN`) e o usuário não vê nada.
- **Auto-reconexão:** uma queda inesperada agenda reconexão ao último endereço (`autoConnect=true`).
  Para sobreviver à morte do processo, forneça um `BleAddressStore` persistente (DataStore /
  SharedPreferences) — o `InMemoryAddressStore` padrão só guarda em memória. Na inicialização,
  chame `fc.transport.restoreSavedAddressAndReconnect()`.
- **`connect()` idempotente:** reconectar ao mesmo endereço já conectado apenas re-emite
  `Connected`, sem derrubar o link vivo.

### 6. Envio confiável (com ACK)

`fc.client.sendConfig/sendInitServing/...` enviam best-effort. Para comandos críticos onde uma perda
silenciosa é inaceitável, use a escrita **confirmada** do transporte, que força `WRITE_TYPE_DEFAULT`
e confirma a entrega via `onCharacteristicWrite`:

```kotlin
fc.transport.sendReliable("INIT_SERVING:300,20,5,1000&") { delivered ->
    // delivered == true  -> dispositivo confirmou a escrita (ACK)
    // delivered == false -> descartada (retries esgotados) ou link caiu antes de completar
}
```

---

## Protocolo de mensagens

Esta seção descreve **como cada mensagem é enviada e recebida** — é o que você precisa para
consumir a lib. A documentação detalhada de cada mensagem está em
[`skills/`](./skills/) (`mytapp_fast_connect-CONFIG-MESSAGE.md` e `mytapp_fast_connect-MESSAGES.md`).

### Regras gerais

- Codificação **UTF-8**; toda mensagem **de saída** termina em **`&`**.
- Campos separados por vírgula `,`, **sem espaços**.
- Mensagens de **entrada** chegam como strings cruas via notificação BLE (CCCD).
- A lib monta o byte string a partir de objetos tipados (`ConfigParams` / `ServingParams`) —
  você nunca concatena a string na mão.
- Antes de enviar, a conexão é validada; se desconectado, retorna `SendResult.NotConnected`.
- `Protocol.VERSION` (no `core`) identifica a versão do **protocolo de fio**; firmware e lib
  evoluem juntos. Versão atual: **v1**.

### Ciclo de vida de uma sessão

```
connect()
   │
   ▼
CONFIG:...&            (configura a torneira — logo após conectar)
   │
   ▼
INIT_SERVING:...&      (libera o serviço — no início do pagamento)
   │
   ▼  respostas do firmware
STATUS:IDLE            → pronto para servir
SERVING:{vol},{vazão}  → progresso (repetido)
FINISH_SERVING:{vol}   → fim (volume final consumido)

MANAGER_START& / MANAGER_STOP&   → fluxo paralelo (cartão de gerente)
```

### De onde vêm os valores

`CONFIG` e `INIT_SERVING` derivam da mesma chamada REST, feita pelo app host
(a lib **não** faz essa chamada — ela só monta e envia a mensagem BLE):

```
GET {baseUrl}/devices/info/{tapId}   →   resposta da torneira "aberta"
```

No app de referência, a `baseUrl` vem do campo `url` do JSON do QRCode de configuração.
O host mapeia os campos dessa resposta para `ConfigParams` / `ServingParams`.

---

### `CONFIG` (saída) — 1ª mensagem

Transmite toda a configuração da torneira. Formato (15 campos):

```
CONFIG:{volumeShown},{stepsForward},{stepsBackward},{tick},{adjust_ms},{cupDist},{RRGGBB},{clientTimeout},{hall 1|0},{integration},{com_mode},{ble_group},{liquid_ml},{rfid_hex 1|0},{foam_ms}&
```

| # | Campo            | `ConfigParams`        | Transformação aplicada pela lib |
|---|------------------|-----------------------|---------------------------------|
| 1 | `volumeShown`    | `volumeShown: Int`    | nenhuma |
| 2 | `stepsForward`   | `stepsForward: Int`   | nenhuma |
| 3 | `stepsBackward`  | `stepsBackward: Int`  | nenhuma |
| 4 | `tick`           | `tick: Int`           | nenhuma |
| 5 | `adjust_ms`      | `adjustSeconds: Double` | **`round(adjustSeconds × 1000)`** → segundos viram ms |
| 6 | `cupDist`        | `cupDist: Int`        | nenhuma |
| 7 | `RRGGBB`         | `ledColor: String`    | **`normalizeLedColor()`** → `RRGGBB` maiúsculo, sem `#` |
| 8 | `clientTimeout`  | `clientTimeout: Int`  | nenhuma |
| 9 | `hall`           | `useHallPositioning: Boolean` | `true → 1`, `false → 0` |
| 10 | `integration`   | `integration: IntegrationMode` | `NONE → 0`, `SMARTPOS → 1`, `ZIGPOS → 2` |
| 11 | `com_mode`      | `comMode: ComMode`    | `UART_ONLY → 0`, `BLE_ONLY → 1`, `BLE_AND_UART → 2`, `BLE_HUB → 3` |
| 12 | `ble_group`     | `bleGroup: BleGroup`  | `OFF → 0`, `A`…`O` → a própria letra |
| 13 | `liquid_ml`     | `liquidMl: Int`       | nenhuma |
| 14 | `rfid_hex`      | `rfidHex: Boolean`    | `true → 1`, `false → 0` |
| 15 | `foam_ms`       | `foamMs: Int`         | nenhuma |

**Campos 10–15** têm default em `ConfigParams` (`NONE`, `BLE_AND_UART`, `OFF`, `400`, `false`,
`2000`) e são **sempre enviados**. No firmware eles são opcionais, mas um campo ausente manteria
o que estiver na flash da placa. Consequência: quem não os preenche **grava esses defaults na
torneira**. `liquid_ml` e `foam_ms` são os valores gravados em flash, usados depois de um reset
até a primeira servida — o `INIT_SERVING` só altera o valor de runtime.

**Limite u16:** os campos numéricos são enviados com teto de `65535`, que é o que a placa guarda
(ela aplica o mesmo corte ao ler). Isso mantém a mensagem abaixo dos 80 bytes do RX da placa
(78 no pior caso); valores negativos continuam resultando em `InvalidPayload`.

**`ledColor`** aceita vários formatos e normaliza para `RRGGBB`:

| Entrada | Saída | | Entrada | Saída |
|---|---|---|---|---|
| `"00FF00"` | `00FF00` | | `"0,255,0"` | `00FF00` |
| `"#00ff00"` | `00FF00` | | `"{0,255,0}"` | `00FF00` |
| inválido / não parseável | `FFFFFF` (fallback) | | | |

**Importante sobre `adjust`:** passe o valor **em segundos** (ex.: `0.25`); a lib aplica
`round(adjustSeconds × 1000)` internamente (→ `250`).

```kotlin
val result = fc.client.sendConfig(
    ConfigParams(
        volumeShown        = 300,
        stepsForward       = 200,
        stepsBackward      = 200,
        tick               = 8,
        adjustSeconds      = 0.25,      // em segundos
        cupDist            = 120,
        ledColor           = "#00FF00", // ou "0,255,0", "00FF00"...
        clientTimeout      = 60,
        useHallPositioning = true,
        // campos 10–15: opcionais na chamada, abaixo com os defaults
        integration        = IntegrationMode.NONE,
        comMode            = ComMode.BLE_AND_UART,
        bleGroup           = BleGroup.OFF,
        liquidMl           = 400,
        rfidHex            = false,
        foamMs             = 2000,
    ),
)
// → CONFIG:300,200,200,8,250,120,00FF00,60,1,0,2,0,400,0,2000&
```

---

### `INIT_SERVING` (saída) — libera o serviço

Enviada após o pagamento aprovado. Formato (4 campos, **sem transformação de unidade**):

```
INIT_SERVING:{liquid},{foam},{foamDecayMinutes},{foamMsAfterDecay}&
```

| # | Campo              | `ServingParams`           |
|---|--------------------|---------------------------|
| 1 | `liquid`           | `liquid: Int`             |
| 2 | `foam`             | `foam: Int`               |
| 3 | `foamDecayMinutes` | `foamDecayMinutes: Int`   |
| 4 | `foamMsAfterDecay` | `foamMsAfterDecay: Int`   |

```kotlin
val result = fc.client.sendInitServing(
    ServingParams(liquid = 300, foam = 20, foamDecayMinutes = 5, foamMsAfterDecay = 1000),
)
// → INIT_SERVING:300,20,5,1000&
```

A resposta esperada é a primeira mensagem de entrada (tipicamente `STATUS:IDLE`).

---

### `MANAGER_START` / `MANAGER_STOP` (saída) — cartão de gerente

Comandos fixos, sem parâmetros, para o fluxo de gerente (sangria, limpeza, servir manual).

```
MANAGER_START&
MANAGER_STOP&
```

```kotlin
fc.client.managerStart()   // → SendResult
fc.client.managerStop()    // → SendResult
```

---

### `STATUS` / `GET_CONFIG` / `PING` (saída) — consultas

Comandos fixos, sem parâmetros, que só perguntam: não mexem na configuração, no motor nem na
válvula, e podem ser enviados a qualquer momento, inclusive durante uma servida.

| Pedido | Resposta | Para que serve |
|--------|----------|----------------|
| `STATUS&` | `STATUS:{estado},1&` | Estado atual (`IDLE` = pronta para servir; `ON_SERVING`, `ON_MANAGER_SERVING`...). O `1` é fixo: decida pelo estado |
| `GET_CONFIG&` | `GET_CONFIG:{9 campos}&` | A configuração que está na torneira, nos 9 primeiros campos do `CONFIG`, mesmas unidades (os campos 10–15 não são devolvidos) |
| `PING&` | `PING:1&` | Teste do enlace |

- Pelo BLE periférico (o caminho da lib), a torneira só responde no firmware OLED com o modo de
  comunicação `BLE` ou `BLE+mTx`. Em `BLE-HUB` (o padrão de fábrica), em `mTx` e no firmware DWIN,
  não vem resposta. Regra prática: se o `INIT_SERVING` recebe o `STATUS:IDLE`, estes também
  recebem resposta.
- Não envie esses comandos enquanto espera a resposta do `INIT_SERVING`: a resposta deles pode
  ser tomada pela dele.
- Ainda não há método tipado no `client`; envie pelo transporte e escute antes de enviar
  (`incomingMessages` não guarda mensagens antigas):

```kotlin
val resposta = async(start = CoroutineStart.UNDISPATCHED) {
    withTimeoutOrNull(2_000L) { fc.client.incomingMessages.first { it.startsWith("STATUS:") } }
}
fc.transport.send("STATUS&")          // ou "GET_CONFIG&" / "PING&", com o prefixo correspondente
val estado = resposta.await()?.removeSuffix("&")?.removePrefix("STATUS:")?.substringBefore(",")
```

Estados possíveis, leitura campo a campo do `GET_CONFIG` e quando cada um responde:
[`skills/mytapp_fast_connect-MESSAGES.md`](./skills/mytapp_fast_connect-MESSAGES.md), seção 4.

---

### Mensagens de entrada (dispositivo → app)

Chegam cruas pelo fluxo único `fc.client.incomingMessages` (um `Flow<String>`). Faça o parse
por prefixo:

```kotlin
fc.client.incomingMessages.collect { msg ->
    when {
        msg.startsWith("STATUS:IDLE")     -> { /* pronto para servir */ }
        msg.startsWith("SERVING:")        -> { /* progresso: {volume},{vazão},... */ }
        msg.startsWith("FINISH_SERVING:") -> { /* fim: {volume final},... */ }
    }
}
```

| Mensagem | Significado | Campos |
|----------|-------------|--------|
| `STATUS:IDLE` | dispositivo pronto/ocioso | — |
| `SERVING:{vol},{vazão},...&` | progresso (emitido repetidamente) | `0`=volume servido, `1`=vazão |
| `FINISH_SERVING:{vol},...&` | fim do serviço | `0`=volume final consumido |

> As mensagens de entrada vêm com `&` no fim; remova-o (`removeSuffix("&")`) antes de parsear.
> Em `FINISH_SERVING`, `volume == 0` indica serviço bloqueado no fluxo de referência.

---

### Tabela-resumo

| Mensagem | Direção | Parâmetros | Origem |
|----------|---------|------------|--------|
| `CONFIG:...&` | saída | 15 campos | `GET /devices/info/{tapId}` |
| `INIT_SERVING:...&` | saída | `liquid, foam, foamDecayMinutes, foamMsAfterDecay` | mesmo endpoint |
| `MANAGER_START&` | saída | — | comando fixo |
| `MANAGER_STOP&` | saída | — | comando fixo |
| `STATUS&` | saída | — | comando fixo (consulta) |
| `GET_CONFIG&` | saída | — | comando fixo (consulta) |
| `PING&` | saída | — | comando fixo (consulta) |
| `STATUS:{estado},1&` | entrada | estado | firmware (resposta ao `INIT_SERVING` e ao `STATUS`) |
| `GET_CONFIG:{9 campos}&` | entrada | os 9 primeiros campos do `CONFIG` | firmware |
| `PING:1&` | entrada | — | firmware |
| `SERVING:{vol},{vazão},...&` | entrada | volume, vazão | firmware |
| `FINISH_SERVING:{vol},...&` | entrada | volume final | firmware |

### `SendResult` — retorno de todo envio

`sendConfig` / `sendInitServing` / `managerStart` / `managerStop` retornam:

| Resultado | Quando ocorre |
|-----------|---------------|
| `Success` | mensagem montada e aceita pelo transporte para entrega |
| `NotConnected` | não havia conexão BLE viva; nada foi enviado |
| `InvalidPayload(field)` | um campo falhou na validação (nomeado em `field`); nada foi enviado |
| `TransportError(reason)` | o transporte rejeitou a mensagem válida |
