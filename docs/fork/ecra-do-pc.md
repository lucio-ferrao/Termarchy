# Ecrã do PC (RDP pelo SSH)

O separador "Ecrã do PC" mostra e controla o ambiente de trabalho do servidor por RDP, dentro da app e pela ligação
SSH que o Termarchy já tem. Não há nada a ligar: em todo o servidor remoto ligado, "Ecrã do PC" é a primeira linha da
lista das sessões (a do telemóvel e a barra lateral do modo de computador), antes dos espaços e sem cabeçalho. Um
toque abre-o numa janela própria (`RemoteDesktopActivity`, uma tarefa por servidor) e liga logo; se já está aberto,
traz a janela para a frente. Um toque longo oferece "Close". O comando do servidor é uma definição avançada em
**Edit Server** (por omissão `krdp-pedido`); se não existir no servidor, a janela mostra o erro.

## Contrato com o servidor

O comando corre num canal exec, com o PATH de um shell de login (`remoteDesktopCommand` em `ShellCommands.kt`), e
recebe um argumento:

- `<comando> start` liga um servidor RDP só em 127.0.0.1 e escreve **uma** linha JSON:
  `{"host":"127.0.0.1","port":3399,"user":"…","password":"…","sha256":"<SHA-256 do certificado TLS, hex>"}`.
  Em erro escreve `{"erro":"…"}` e sai com código ≠ 0; a mensagem aparece no ecrã.
- `<comando> stop` desliga-o. Convém que o servidor também se desligue sozinho sem ligações.

O host e a porta são vistos do servidor: o túnel é um `direct-tcpip` do SSH.

## Fluxo (`rdp/RemoteDesktops.kt`)

1. `start` pelo SSH; lê-se o JSON (a última linha que começa por `{`). O `krdp-pedido` pede primeiro uma aprovação
   assinada no telemóvel (até 60 s): entretanto a janela diz "À espera da aprovação no telemóvel…". Um comando exec
   a correr não tem prazo no Termarchy.
2. `PortForwards.open` com porta 0: encaminhamento local numa porta livre do telemóvel (aparece na barra de teclas e
   na notificação, como os outros encaminhamentos).
3. `RdpConnection` liga a `127.0.0.1:<porta>` com a conta do JSON. O certificado só é aceite se o SHA-256 for o do
   JSON (`CertificateAcceptedFingerprints` do FreeRDP, com `AutoDenyCertificate`; o callback de verificação recusa
   sempre e diz porquê).
4. Ao fechar (botão, "Close" na lista, ou a janela tirada dos recentes): RDP, encaminhamento e `stop`. O Voltar só
   volta à lista; a ligação fica.

## Cliente RDP nativo

`compose-app/src/main/rdp/`:

- `termarchy_rdp.c` — a ponte JNI (`RdpNative`/`RdpCallbacks`): liga, desenha num `Bitmap` ARGB_8888, ponteiro do
  servidor, rato, scancodes e Unicode. Não usa nada da app aFreeRDP (nem o Java nem o `libfreerdp-android`).
- `build-freerdp.sh` — descarrega o FreeRDP 3.35.0 (etiqueta git) e o OpenSSL 4.0.1 (hash verificado), compila os
  dois estáticos e liga tudo numa só `libtermarchy-rdp.so` com `--gc-sections`, que só exporta as funções JNI.
  Canais: só `drdynvc`, `rdpgfx` e `disp`. H.264 (AVC420, o que o KRdp manda) pelo MediaCodec do telemóvel
  (`WITH_MEDIACODEC`, experimental no FreeRDP): nenhuma biblioteca de codecs.
- O Gradle (`buildTermarchyRdp`, antes de `preArm64*Build`) corre o script só para arm64-v8a e só no sabor arm64.
  As fontes e as compilações ficam em `build/freerdp-android/` na raiz (ou `FREERDP_WORK_DIR`), fora do alcance do
  `clean`; cada versão do script tem a sua pasta. A primeira vez demora uns minutos e precisa da rede.

Tamanho: `libtermarchy-rdp.so` ~4,2 MB (sem compressão, como as outras bibliotecas no APK).

## Licenças

FreeRDP e OpenSSL são Apache 2.0. O script copia as duas licenças para `assets/licenses/rdp/` do APK arm64, com um
README que diz as versões. As fontes não são alteradas.

## Gestos

- Toque: clique esquerdo no ponto. Com a tecla "clique direito" da barra armada: clique direito.
- Toque longo: clique direito; toque longo e depois mover: arrastar com o botão esquerdo.
- Um dedo a arrastar: desloca a imagem aproximada.
- Dois dedos: afastar/juntar aproxima e afasta (até 8×), arrastando a imagem com eles; deslizar juntos sem mudar a
  distância é a roda (vertical e horizontal). O gesto decide-se pelo primeiro movimento.
- Rato físico (modo de computador): movimento, três botões e roda tal e qual; o ponteiro do Android some por cima da
  imagem e desenha-se o do servidor.
- Teclado do ecrã: texto em Unicode (a composição vai-se corrigindo com retrocessos), Enter/retrocesso/setas como
  scancodes; diz ao Lume `org.ferrao.homekey.context=fullscreen:rdp`. Barra de teclas: Esc, Tab, setas, Ctrl, Alt… como
  scancodes; Ctrl/Alt armados com uma letra fazem o atalho. Teclado físico: scancodes (a disposição é a do servidor).

## Fora da fase 1

Som, área de transferência, vários monitores, redimensionar o ambiente de trabalho ao telemóvel (o canal `disp` já
vai compilado), reconexão automática, parar de receber imagem em segundo plano.
