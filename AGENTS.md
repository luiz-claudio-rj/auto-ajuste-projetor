# Orientações para assistentes de IA

Auto Ajuste corrige keystone e foco de um projetor TD95 Pro usando a câmera do celular. Um app Android no projetor serve uma página HTTPS local; o celular mede pela câmera e comanda o projetor pela rede.

Responda em português do Brasil. Mantenha os textos do app e da página em pt-BR.

## Regras de segurança do aparelho

Estas regras protegem um projetor real. Valem mesmo que uma tarefa pareça pedir o contrário.

- **Nunca chame o código 15 de `IProjectorCtrl`.** Ele apaga o keystone manual do usuário. O `Ksd.java` não expõe essa chamada de propósito.
- **Nunca chame o código 4 de `IMotorCtrl` (`StepperReset`).**
- Antes de mudar o keystone, guarde os cantos atuais. As propriedades ficam em `persist.sys.keystone.{lt,lb,rb,rt}`.
- O motor passa sempre por `FocusMotor.java`, que limita o passo e a distância da origem. Não contorne esses limites.
- `Keystone.validate()` é a última barreira antes do firmware. Não enfraqueça essa validação.
- Instalar o app não deve mudar o keystone. Compare os cantos antes e depois da instalação.

## Segredos

- Nunca faça commit de `certs/`, `assets/tls.p12`, `assets/ca.crt` ou `tests/fixtures/`.
- `tests/fixtures/` tem fotos de um quarto real. Não publique, nem use em páginas ou documentação.
- Screenshots do projetor na tela de QR mostram o código de acesso e o IP. Não publique.
- O código de acesso (`?t=`) não deve aparecer em commits, documentação ou respostas públicas.
- Use `git add` por arquivo, nunca `git add .`.

## Comandos

```sh
node tests/keystone.test.js    # testes da medição, sem aparelho
certs/gerar.sh <ip>            # uma vez por projetor
./build.sh                     # gera build/autoajuste.apk, sem Gradle
./build.sh install             # instala com adb; defina ANDROID_SERIAL se houver mais de um aparelho
```

Precisa de Android SDK com `build-tools` 36.1.0 e `platforms/android-36`, JDK e `~/.android/debug.keystore`. Em comandos `adb` dentro de laços, use `</dev/null`, senão o `adb` consome a entrada do laço. `adb` com o aparelho fora da rede espera para sempre: confirme a conexão com `adb devices` antes de instalar.

## Mapa do código

| Arquivo | Papel |
|---|---|
| `src/br/autoajuste/MainActivity.java` | Telas projetadas, rotas da API, código de acesso |
| `src/br/autoajuste/HttpsServer.java` | Servidor HTTPS local e seus limites |
| `src/br/autoajuste/Keystone.java` | Lê, valida e aplica os cantos |
| `src/br/autoajuste/FocusMotor.java` | Movimento seguro da lente |
| `src/br/autoajuste/Ksd.java` | Binder do `KsdSystemService` por reflexão |
| `assets/index.html` | Interface do celular, foco automático, zoom |
| `assets/keystone.js` | Nível, detecção dos pontos, geometria |
| `assets/code.html` | Entrada do código de acesso |
| `docs/index.html` | Página do GitHub Pages, sem dependências |

## Coordenadas do keystone

- As propriedades do firmware usam **y para cima**, de 0 a 1077. A API do app usa **y para baixo**, na ordem TL, TR, BR, BL. A conversão é `MAX_Y - y`, não `1080 - y`.
- Valores acima de 1077 são recusados pelo firmware sem erro.
- `setKeyStone` recebe a ordem `tl, bl, br, tr`, diferente da API.

## O que já deu errado

Antes de mudar a medição, leia isto. Cada item custou uma rodada de testes reais.

- **Teste o caminho real.** Um espelhamento em `levelFrame` passou despercebido porque a simulação pulava essa função. O quadro de nível precisa ter determinante +1.
- **iPhone e Android reportam a gravidade com sinais opostos.** O app resolve isso exigindo que "baixo" aponte para +y da imagem.
- **Sala clara quebra limiar global.** A parede vira uma mancha só. A detecção usa contraste local (`topHat`) e reconhece a grade pela geometria.
- **Não mostre texto na tela de pontos.** Letras viram falsos pontos para a câmera.
- **Com perspectiva, uma grade deslocada pode acertar mais que a verdadeira.** Só aceite grade completa e consistente depois do refinamento.
- **"Foto tremida" pode não ser tremor.** Muitas tentativas falhando indica erro constante, e não mão instável.
- **Ao girar o iPhone, o tamanho do vídeo muda depois do `resize` da janela.** Por isso existe o evento `resize` do elemento de vídeo.
- **O Safari não expõe `focusMode`.** A trava de foco usa `focusDistance`, e ainda não foi confirmada em iPhone real.

## Como depurar

Prefira evidência a hipótese. Com o aparelho conectado:

```sh
adb logcat -d | grep 'AutoAjuste: diag:'
adb pull /data/data/br.autoajuste/cache/ultimo-quadro.jpg
```

O registro `diag` traz viewport, capacidades da câmera, resultado da trava de foco e números de cada medição do keystone. `ultimo-quadro.jpg` é a foto da última falha, com o quarto do usuário: não publique. Reproduza a falha com a foto antes de corrigir, e confirme que o teste falha sem a correção.

## Limitações conhecidas

- O app assume o celular de frente para a parede. Inclinação para cima, para baixo ou para os lados não é compensada.
- Foi testado em um único TD95 Pro. Não afirme compatibilidade com outros aparelhos.
- O código de acesso é fixo depois de sorteado.

## Mudanças

- Antes de dar algo por funcionando, diga como foi verificado: teste, simulação ou aparelho real.
- Atualize `versionCode` e `versionName` em `AndroidManifest.xml` a cada mudança instalada no projetor.
- Mantenha README, `docs/index.html` e este arquivo de acordo com o estado real do projeto.
- Commits em português, com prefixos `feat:`, `fix:`, `docs:`, `test:`, `chore:`.
