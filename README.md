# Auto Ajuste

Corrige o keystone e o foco do projetor smart TD95 Pro usando a câmera do celular. O app roda no projetor, e o celular conversa direto com ele pelo Wi-Fi, sem nuvem e sem conta.

Página do projeto: https://luiz-claudio-rj.github.io/auto-ajuste-projetor/

## Como funciona

1. O app no projetor abre um servidor HTTPS local e mostra um QR Code, o endereço e um código de acesso.
2. No celular, a página usa a câmera. O projetor mostra 15 pontos, o app calcula a geometria da parede e aplica o maior retângulo 16:9 nivelado.
3. Para o foco, o projetor mostra um padrão fino, e o motor da lente varre as posições até achar a mais nítida.

## Antes de instalar

- Feito e testado em um único TD95 Pro. Ele usa um serviço interno do firmware (`KsdSystemService`), então outros projetores provavelmente não vão funcionar.
- Keystone testado no iPhone. Foco testado no Android. A trava do foco da câmera do iPhone ainda não foi confirmada.
- O celular precisa estar de frente para a parede. De lado, a imagem fica retangular só daquele ponto de vista.
- O projetor não tem câmera nem sensor de foco. Sem o celular, o app não ajusta nada.

## Instalar

Precisa de ADB ativado no projetor, Android SDK (`build-tools` 36.1.0 e `platforms/android-36`), JDK e uma chave de depuração em `~/.android/debug.keystore`.

Não existe APK pronto, porque o certificado é gerado para o IP do seu projetor:

```sh
adb connect <ip-do-projetor>:5555
certs/gerar.sh <ip-do-projetor>
./build.sh install
```

Reserve o IP do projetor no roteador. Se ele mudar, gere o certificado de novo.

## Certificado

A câmera do navegador só funciona em HTTPS. `certs/gerar.sh` cria uma autoridade certificadora, emite um certificado só para o IP informado e apaga a chave da autoridade. Quem instalar `ca.crt` no celular confia apenas nesse certificado. A autoridade também tem restrição de nome, e ninguém consegue emitir outro com ela.

Sem instalar `ca.crt`, o app funciona pelo navegador depois de aceitar o aviso de segurança. Instalar é necessário para usar como app na Tela de Início do iPhone.

Mantenha `certs/` e `assets/tls.p12` fora do Git. O `.gitignore` já cuida disso.

## Testes

```sh
node tests/keystone.test.js
```

Os testes com fotos reais são pulados quando `tests/fixtures/` não existe.

## Estrutura

- `src/`: app Android, servidor HTTPS e controle do motor e do keystone
- `assets/`: página do celular e medição (`keystone.js`)
- `docs/`: página do GitHub Pages

## Créditos e licença

Licença MIT. Inclui [ZXing](https://github.com/zxing/zxing) (Apache 2.0) em `libs/`.

Este projeto não é afiliado ao fabricante do projetor. Use por sua conta e risco.
