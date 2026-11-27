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

Reserve o IP do projetor no roteador. Se ele mudar, gere o certificado de novo. O passo a passo completo está em [Certificado](#certificado).

## Certificado

A câmera do navegador só funciona em HTTPS. Como o projetor não tem um domínio público, cada instalação gera o próprio certificado.

### Gerar

Precisa do OpenSSL 1.1.1 ou mais novo. Testado com o OpenSSL 3.6. No macOS, o `openssl` do sistema pode ser o LibreSSL: se o script falhar, instale com `brew install openssl` e coloque esse no `PATH`.

1. Descubra o IP do projetor e reserve esse IP no roteador.
2. Gere os arquivos:

   ```sh
   certs/gerar.sh <ip-do-projetor>
   ```

3. Compile e instale o app, porque o certificado vai dentro do APK:

   ```sh
   ./build.sh install
   ```

O script cria estes arquivos:

| Arquivo | O que é | Pode publicar? |
|---|---|---|
| `certs/ca.crt`, `assets/ca.crt` | Certificado da autoridade, que vai para o celular | Sim, não tem segredo, mas é específico do seu projetor |
| `certs/tls.crt` | Certificado do servidor, válido só para o IP informado | Sim, mas não precisa |
| `certs/tls.key` | Chave privada do servidor | **Não** |
| `assets/tls.p12` | Chave e certificado que o app usa | **Não** |

O `.gitignore` já deixa todos esses arquivos fora do Git. Confira com `git status` antes de enviar.

### Por que é seguro confiar nele

O script cria uma autoridade certificadora, emite um certificado para o IP informado e apaga a chave da autoridade logo em seguida. Por isso:

- ninguém consegue emitir outro certificado com essa autoridade, nem você;
- o certificado do servidor vale só para aquele IP e para `projetor.local`;
- a autoridade também tem restrição de nome para esses dois destinos;
- quem copiar a chave do servidor do projetor não consegue se passar por outros sites.

### Usar sem instalar

Abra o endereço no navegador e aceite o aviso de segurança. Na tela de aviso do iPhone, toque em Mostrar Detalhes e em visitar este site. O app funciona assim, mas o navegador continua mostrando "Não Seguro".

### Instalar no iPhone

É necessário para usar o app pela Tela de Início, sem a barra do Safari.

1. No Safari, abra `https://<ip-do-projetor>:8443`.
2. Toque em **Instalar como app no iPhone** e baixe o certificado.
3. Em Ajustes, toque em **Perfil Baixado**, sem instalar ainda.
4. Toque em **Mais Detalhes** e compare o SHA-256 com o da tela do projetor.
5. Se forem iguais, instale o perfil. Se forem diferentes, não instale: alguém pode ter trocado o arquivo no caminho.
6. Em **Ajustes, Geral, Sobre, Ajustes de Confiança de Certificados**, ative **Projetor TD95 Pro Auto Ajuste**.
7. Volte ao Safari, toque em **Compartilhar** e em **Adicionar à Tela de Início**.

A comparação precisa ser feita na tela do projetor. A página do celular ainda chega por uma conexão não verificada, e quem interceptar essa conexão também pode alterar o que ela mostra.

### Instalar no Android

O nome das telas muda conforme o aparelho. Depois de baixar o certificado e comparar o SHA-256, procure nos ajustes por **Certificado de CA** e instale `ca.crt`.

### Quando gerar de novo

- **O IP do projetor mudou.** O navegador volta a mostrar erro de certificado.
- **O certificado venceu.** Ele vale por 800 dias, e `openssl x509 -in certs/tls.crt -noout -enddate` mostra a data.
- **A chave pode ter vazado.** Por exemplo, se `tls.key` ou `tls.p12` foram publicados.

Para isso, rode `certs/gerar.sh <ip>` de novo, rode `./build.sh install` e, no celular, apague o perfil antigo em **Ajustes, Geral, VPN e Gerenciamento de Dispositivos** antes de instalar o novo. Como a chave da autoridade foi apagada, não dá para renovar só o certificado do servidor.

### Problemas comuns

| Sintoma | Causa provável |
|---|---|
| `Falta o certificado` no build | `certs/gerar.sh` ainda não foi executado |
| Script falha em `-addext` ou `nameConstraints` | `openssl` antigo ou LibreSSL |
| O site abre, mas o certificado aparece como inválido | IP diferente do usado em `gerar.sh`, ou a confiança não foi ativada no passo 6 |
| O projetor não mostra o SHA-256 | `assets/ca.crt` não entrou no APK: gere e compile de novo |

## Testes

```sh
node tests/keystone.test.js
```

Os testes com fotos reais são pulados quando `tests/fixtures/` não existe.

## Estrutura

- `src/`: app Android, servidor HTTPS e controle do motor e do keystone
- `assets/`: página do celular e medição (`keystone.js`)
- `docs/`: página do GitHub Pages
- `AGENTS.md`: orientações para assistentes de IA que forem mexer no projeto

## Créditos e licença

Feito por [Luiz Claudio](https://oluiz.dev). Licença MIT. Inclui [ZXing](https://github.com/zxing/zxing) (Apache 2.0) em `libs/`.

Este projeto não é afiliado ao fabricante do projetor. Use por sua conta e risco.
