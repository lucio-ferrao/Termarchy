"""Mantém um Camoucat visível, com perfil permanente e a extensão do Ferrolho, e executa os
comandos (código Python) que chegam pelo socket privado. No código: `ctx` (o contexto), `pg`
(a página atual), `nova()` (abre um separador e torna-o o atual) e `ev(js, segundos)` (o
evaluate com tempo limite). O que for impresso volta ao cliente (`cfx`).

Tempos limite: o Playwright desiste ao fim de 30 s em cada navegação, clique, espera ou leitura.
O `evaluate` não tem limite próprio, por isso usa-se o `ev`, que corre o JavaScript numa corrida
com um temporizador dentro da página. Nada de sinais: um SIGALRM a meio do ciclo de eventos do
Playwright deixou-o a girar a 100 % (20/12/2026).

Vigia (29/12/2026): um segundo socket, `camoufox-lira-watch.sock`, para o Termarchy seguir o browser.
Cada ligação recebe linhas JSON: a lista dos separadores quando muda, e as imagens, os diálogos e o
texto dos separadores que segue; manda linhas JSON com o que fazer neles (ver `acao`). Nada é pedido
de tempos a tempos: a lista sai dos eventos do Playwright e as imagens do screencast, só quando mudam.
Tudo corre nesta única thread: as imagens e a lista saem mesmo durante um comando do `cfx` (os
eventos do Playwright correm enquanto ele espera), mas o que o vigia manda fazer espera que o
comando acabe."""
import asyncio, base64, contextlib, hashlib, io, json, os, re, select, socket, time, traceback
os.environ["CAMOUCAT_TELEMETRY"] = "0"
from camoucat.sync_api import Camoucat

BASE = os.path.expanduser("~/.local/share/camoufox-lira")
RUNTIME = os.environ.get("XDG_RUNTIME_DIR", "/tmp")
SOCK = os.path.join(RUNTIME, "camoufox-lira.sock")
SOCK_VIGIA = os.path.join(RUNTIME, "camoufox-lira-watch.sock")
# a extensão do Ferrolho, no clone do ferrolho ao lado deste repositório
EXT = os.path.normpath(os.path.join(os.path.dirname(os.path.realpath(__file__)),
                                    "../../../ferrolho/ferrolho-extensao/extensao"))
LIMITE_PLAYWRIGHT = 30_000
LIMITE_ACAO = 5_000  # o que o vigia manda fazer não prende o ciclo mais do que isto
QUALIDADE_JPEG = 60
TEXTO_INTERVALO = 1.5  # o texto de uma página que muda relê-se no máximo a este ritmo
CAPTURA_SEM_IMAGEM = 1.0  # sem imagem do screencast há este tempo (ecrã bloqueado), captura-se uma
PULSO = 0.03  # com vigias ligados, o ciclo deixa correr os eventos do Playwright este tempo
# Os títulos mudam muitas vezes por JavaScript depois de a página carregar, sem evento no Playwright: relêem-se estes
# segundos depois de cada navegação ou carregamento, e com cada imagem nova de um separador seguido (no máximo a cada 2 s).
RELER_TITULOS = (1.0, 3.0)
TITULOS_COM_IMAGEM = 2.0

# Wayland nativo (21/12/2026): em X11 (XWayland) o Camoucat, ao encravar, deixou o rato preso com o cursor de
# proibido. O WAYLAND_DISPLAY nem sempre vem no ambiente de quem o lança (systemd-run, sessões sem ecrã).
env = dict(os.environ, GDK_BACKEND="wayland", MOZ_ENABLE_WAYLAND="1")
env.setdefault("WAYLAND_DISPLAY", "wayland-0")
env.pop("DISPLAY", None)


def escuta(caminho):
    with contextlib.suppress(FileNotFoundError):
        os.unlink(caminho)
    s = socket.socket(socket.AF_UNIX)
    s.bind(caminho)
    os.chmod(caminho, 0o600)
    s.listen(4)
    return s


# --- O texto da página: a árvore de acessibilidade do Playwright (aria_snapshot, modo "ai", com referências) ---

# Papéis mostrados numa só linha: o nome já diz o que o texto de dentro diz.
INTEIROS = {"heading", "link", "button", "textbox", "searchbox", "combobox", "checkbox", "radio", "switch", "tab",
            "menuitem", "option", "columnheader"}
CAMPOS = {"textbox", "searchbox", "combobox"}
LINHA_ARIA = re.compile(
    r'^(?P<ind>\s*)- (?:(?P<prop>/[\w-]+)|(?P<papel>[A-Za-z]+)(?: "(?P<nome>(?:[^"\\]|\\.)*)")?(?P<attrs>(?: \[[^\]]*\])*))'
    r'(?::\s?(?P<texto>.*))?$')


def sem_aspas(t):
    t = (t or "").strip()
    if len(t) >= 2 and t[0] == t[-1] and t[0] in "\"'":
        with contextlib.suppress(ValueError):
            return json.loads(t) if t[0] == '"' else t[1:-1]
    return t


def linhas_texto(snapshot):
    """O snapshot em linhas: papel, nome, valor, nível, marcado e a referência para clicar."""
    nos = [m for m in map(LINHA_ARIA.match, snapshot.splitlines()) if m and not m["prop"]]
    linhas, salta = [], None
    for i, m in enumerate(nos):
        ind = len(m["ind"])
        if salta is not None:
            if ind > salta:
                continue
            salta = None
        papel = m["papel"]
        nome = json.loads(f'"{m["nome"]}"') if m["nome"] is not None else ""
        texto = sem_aspas(m["texto"])
        folha = i + 1 == len(nos) or len(nos[i + 1]["ind"]) <= ind
        attrs = dict(re.findall(r"\[(\w+)(?:=([^\]]*))?\]", m["attrs"] or ""))
        ref = attrs.get("ref")
        if papel == "text":
            if texto:
                linhas.append({"role": "StaticText", "name": texto})
            continue
        if papel in INTEIROS and (nome or papel in CAMPOS):
            linhas.append({
                "role": papel, "name": nome, "ref": ref,
                "value": texto if papel in CAMPOS else None,
                "level": int(attrs["level"]) if attrs.get("level", "").isdigit() else None,
                "checked": ("checked" in attrs and attrs["checked"] != "false") if papel in ("checkbox", "radio", "switch") else None,
            })
            salta = ind
            continue
        if papel == "img" and nome:
            linhas.append({"role": "image", "name": nome})
            continue
        if texto or (nome and folha):
            # um elemento qualquer com texto na própria linha (parágrafo, genérico) ou só com o nome (célula)
            linhas.append({"role": "StaticText", "name": texto or nome})
    return linhas


# --- Os vigias ---

class Vigia:
    """Uma ligação do Termarchy: o que lhe falta mandar, e os separadores que segue (e com texto)."""

    def __init__(self, con):
        con.setblocking(False)
        self.con = con
        self.entrada = b""
        self.saida = bytearray()
        self.imagens = {}  # página → a última imagem por mandar; uma nova substitui a que não saiu
        self.segue = set()
        self.texto = set()
        self.morto = False

    def manda(self, msg):
        self.saida += (json.dumps(msg, ensure_ascii=False) + "\n").encode()
        self.despeja()

    def imagem(self, pid, linha):
        self.imagens[pid] = linha
        self.despeja()

    def despeja(self):
        """Manda o que puder sem esperar. As imagens só saem com o resto já mandado: com a ligação lenta perdem-se
        as do meio, nunca o resto."""
        while not self.morto:
            if not self.saida and self.imagens:
                self.saida += self.imagens.pop(next(iter(self.imagens)))
            if not self.saida:
                return
            try:
                n = self.con.send(self.saida)
            except (BlockingIOError, InterruptedError):
                return
            except OSError:
                self.morto = True
                return
            del self.saida[:n]

    def linhas(self):
        """As linhas inteiras que chegaram; None com a ligação fechada."""
        try:
            b = self.con.recv(65536)
        except (BlockingIOError, InterruptedError):
            return []
        except OSError:
            b = b""
        if not b:
            self.morto = True
            return None
        self.entrada += b
        *prontas, self.entrada = self.entrada.split(b"\n")
        return [json.loads(l) for l in prontas if l.strip()]


# passthrough (31/12/2026): sem identidade sorteada, o browser mostra esta máquina, com as fontes e os emojis do
# sistema; com identidade só via as fontes do pacote do sistema operativo que fingia.
with Camoucat(headless=False, persistent_context=True, user_data_dir=os.path.join(BASE, "perfil"),
              addons=[EXT], env=env, passthrough=True) as ctx:
    ctx.set_default_timeout(LIMITE_PLAYWRIGHT)
    ctx.set_default_navigation_timeout(LIMITE_PLAYWRIGHT)
    ns = {"ctx": ctx, "pg": ctx.pages[0] if ctx.pages else ctx.new_page()}

    def nova():
        ns["pg"] = ctx.new_page()
        return ns["pg"]

    def ev(js, segundos=20, pagina=None):
        """`js` é uma função (texto) sem argumentos; desiste ao fim de `segundos`."""
        corrida = (
            "async ([f, ms]) => Promise.race([(0, eval)(f)(), "
            "new Promise((_, nao) => setTimeout(() => nao(new Error('evaluate passou de ' + ms + ' ms')), ms))])"
        )
        return (pagina or ns["pg"]).evaluate(corrida, [js, int(segundos * 1000)])

    ns["nova"] = nova
    ns["ev"] = ev

    vigias = []
    ids, paginas = {}, {}  # página → id e id → página; os ids valem enquanto o controlador corre
    contador = [0]
    lista = {"suja": True, "ultima": None, "reler": [], "com_imagem": 0.0}
    imagem = {}  # id → {"hash", "linha", "quando", "nova"}: a última imagem de cada página seguida
    texto_lido = {}  # id → (quando, linhas)
    dialogos = {}  # id → o diálogo à espera de resposta
    em_screencast = set()

    def seguidores(pid):
        return [v for v in vigias if pid in v.segue and not v.morto]

    def suja(*_):
        lista["suja"] = True

    def navegada(*_):
        suja()
        agora = time.monotonic()
        if vigias:
            lista["reler"] += [agora + d for d in RELER_TITULOS]

    def regista(p):
        contador[0] += 1
        pid = f"p{contador[0]}"
        ids[p], paginas[pid] = pid, p

        def fechou(_):
            ids.pop(p, None)
            paginas.pop(pid, None)
            imagem.pop(pid, None)
            texto_lido.pop(pid, None)
            dialogos.pop(pid, None)
            em_screencast.discard(pid)
            suja()

        def navegou(frame):
            if frame == p.main_frame:
                navegada()

        def dialogo(d):
            # sem ninguém a seguir, o mesmo que o Playwright faz sem ouvintes: recusa-o
            if not seguidores(pid):
                with contextlib.suppress(Exception):
                    d.dismiss()
                return
            dialogos[pid] = d
            for v in seguidores(pid):
                v.manda({"t": "dialog", "page": pid, "type": d.type, "message": d.message, "default": d.default_value})

        p.on("close", fechou)
        p.on("framenavigated", navegou)
        p.on("domcontentloaded", navegada)
        p.on("load", navegada)
        p.on("dialog", dialogo)
        suja()

    for p in ctx.pages:
        regista(p)
    ctx.on("page", regista)

    def manda_lista(forcar=None):
        agora = time.monotonic()
        if any(t <= agora for t in lista["reler"]):
            lista["reler"] = [t for t in lista["reler"] if t > agora]
            lista["suja"] = True
        if not vigias or not (lista["suja"] or forcar):
            return
        lista["suja"] = False
        itens = []
        for p in list(ctx.pages):
            pid = ids.get(p)
            if pid is None:
                continue
            titulo = ""
            with contextlib.suppress(Exception):
                titulo = p.title()
            itens.append({"id": pid, "title": titulo, "url": p.url})
        msg = {"t": "pages", "pages": itens}
        if msg != lista["ultima"]:
            lista["ultima"] = msg
            for v in vigias:
                v.manda(msg)
        elif forcar:
            forcar.manda(msg)

    def nova_imagem(pid, dados, w, h):
        h_ = hashlib.blake2b(dados, digest_size=16).digest()
        atual = imagem.setdefault(pid, {"hash": None, "linha": None, "quando": 0.0, "nova": False})
        atual["quando"] = time.monotonic()
        if h_ == atual["hash"]:
            return
        atual["hash"] = h_
        atual["nova"] = True
        if atual["quando"] - lista["com_imagem"] >= TITULOS_COM_IMAGEM:
            lista["com_imagem"] = atual["quando"]
            lista["suja"] = True
        atual["linha"] = (json.dumps({"t": "frame", "page": pid, "w": w, "h": h,
                                      "jpeg": base64.b64encode(dados).decode()}) + "\n").encode()
        for v in seguidores(pid):
            v.imagem(pid, atual["linha"])

    def segue(pid):
        p = paginas.get(pid)
        if p is None or pid in em_screencast:
            return
        # um separador atrás de outros não se desenha
        with contextlib.suppress(Exception):
            p.bring_to_front()
        p.screencast.start(on_frame=lambda f, pid=pid: nova_imagem(pid, f["data"], f["viewportWidth"], f["viewportHeight"]),
                           quality=QUALIDADE_JPEG)
        em_screencast.add(pid)

    def larga(pid):
        if pid not in em_screencast or seguidores(pid):
            return
        em_screencast.discard(pid)
        p = paginas.get(pid)
        if p is not None:
            with contextlib.suppress(Exception):
                p.screencast.stop()

    def captura(pid):
        """Uma imagem pedida ao browser: o screencast não manda nada enquanto ele não desenha (ecrã bloqueado)."""
        p = paginas.get(pid)
        if p is None:
            return
        tamanho = p.viewport_size or p.evaluate("({width: innerWidth, height: innerHeight})")
        dados = p.screenshot(type="jpeg", quality=QUALIDADE_JPEG, scale="css", timeout=LIMITE_ACAO)
        nova_imagem(pid, dados, tamanho["width"], tamanho["height"])

    def le_texto(pid, para=None):
        p = paginas.get(pid)
        if p is None:
            return
        linhas = linhas_texto(p.aria_snapshot(mode="ai", timeout=LIMITE_ACAO))
        antes = texto_lido.get(pid)
        texto_lido[pid] = (time.monotonic(), linhas)
        msg = {"t": "text", "page": pid, "lines": linhas}
        destino = [para] if para else [v for v in vigias if pid in v.texto]
        if para or antes is None or antes[1] != linhas:
            for v in destino:
                v.manda(msg)

    def acao(v, a, rodas):
        """O que o vigia manda fazer. As rodas seguidas da mesma página juntam-se numa só (`rodas`)."""
        tipo, pid = a.get("a"), a.get("page")
        p = paginas.get(pid)
        if tipo == "follow":
            v.segue.add(pid)
            segue(pid)
            atual = imagem.get(pid)
            if atual and atual["linha"]:
                v.imagem(pid, atual["linha"])
            if pid in dialogos:
                d = dialogos[pid]
                v.manda({"t": "dialog", "page": pid, "type": d.type, "message": d.message, "default": d.default_value})
            return
        if tipo == "unfollow":
            v.segue.discard(pid)
            v.texto.discard(pid)
            larga(pid)
            return
        if tipo == "text":
            if a.get("on"):
                v.texto.add(pid)
                le_texto(pid, para=v)
            else:
                v.texto.discard(pid)
            return
        if p is None:
            return
        if tipo == "wheel":
            r = rodas.setdefault(pid, {"x": a["x"], "y": a["y"], "dx": 0.0, "dy": 0.0})
            r["dx"] += a.get("dx", 0)
            r["dy"] += a.get("dy", 0)
            return
        if tipo == "click":
            p.mouse.click(a["x"], a["y"])
        elif tipo == "type":
            if a.get("text"):
                p.keyboard.insert_text(a["text"])
        elif tipo == "key":
            p.keyboard.press(a["key"])
        elif tipo == "navigate":
            p.goto(a["url"], wait_until="commit", timeout=LIMITE_ACAO)
        elif tipo == "back":
            p.go_back(wait_until="commit", timeout=LIMITE_ACAO)
        elif tipo == "reload":
            p.reload(wait_until="commit", timeout=LIMITE_ACAO)
        elif tipo == "close":
            p.close()
        elif tipo == "ref_click":
            p.locator(f"aria-ref={a['ref']}").click(timeout=LIMITE_ACAO)
        elif tipo == "ref_focus":
            p.locator(f"aria-ref={a['ref']}").focus(timeout=LIMITE_ACAO)
        elif tipo == "dialog":
            d = dialogos.pop(pid, None)
            if d is not None:
                if a.get("accept"):
                    d.accept(a.get("text") or "") if d.type == "prompt" else d.accept()
                else:
                    d.dismiss()
                for o in seguidores(pid):
                    o.manda({"t": "dialog_closed", "page": pid})

    def atende_vigia(v):
        pedidos = v.linhas()
        if pedidos is None:
            return
        rodas = {}
        for a in pedidos:
            try:
                acao(v, a, rodas)
            except Exception as erro:
                v.manda({"t": "error", "page": a.get("page"), "message": str(erro).splitlines()[0][:300]})
        for pid, r in rodas.items():
            with contextlib.suppress(Exception):
                p = paginas[pid]
                p.mouse.move(r["x"], r["y"])
                p.mouse.wheel(r["dx"], r["dy"])

    def ciclo_vigias():
        """O trabalho que só os vigias pedem: a lista, os mortos, a captura de uma página parada e o texto."""
        for v in [v for v in vigias if v.morto]:
            vigias.remove(v)
            v.con.close()
            for pid in list(v.segue):
                larga(pid)
        manda_lista()
        agora = time.monotonic()
        for pid in list(em_screencast):
            atual = imagem.get(pid)
            if atual is None or agora - atual["quando"] > CAPTURA_SEM_IMAGEM:
                imagem.setdefault(pid, {"hash": None, "linha": None, "quando": 0.0, "nova": False})["quando"] = agora
                with contextlib.suppress(Exception):
                    captura(pid)
            atual = imagem.get(pid)
            lido = texto_lido.get(pid)
            if (atual and atual["nova"] and any(pid in v.texto for v in vigias)
                    and (lido is None or agora - lido[0] >= TEXTO_INTERVALO)):
                atual["nova"] = False
                with contextlib.suppress(Exception):
                    le_texto(pid)

    def atende_comando(con):
        with con:
            # Um cliente que nunca acaba de enviar não prende os outros.
            con.settimeout(10)
            dados = b""
            try:
                while not dados.endswith(b"\0"):
                    b = con.recv(65536)
                    if not b:
                        break
                    dados += b
            except OSError:
                return
            saida = io.StringIO()
            with contextlib.redirect_stdout(saida):
                try:
                    exec(dados.rstrip(b"\0").decode(), ns)
                except Exception:
                    traceback.print_exc(file=saida)
            # O cliente pode ter desistido (timeout) antes de o comando acabar.
            with contextlib.suppress(OSError):
                con.sendall(saida.getvalue().encode() or b"(sem saida)\n")

    srv = escuta(SOCK)
    srv_vigia = escuta(SOCK_VIGIA)
    print("pronto", SOCK, SOCK_VIGIA, flush=True)
    while True:
        leitura = [srv, srv_vigia] + [v.con for v in vigias]
        escrita = [v.con for v in vigias if v.saida or v.imagens]
        # Sem vigias, nada a fazer até chegar alguém. Com eles, o ciclo não para: os eventos do Playwright (imagens,
        # navegações) só correm enquanto se chama o Playwright, e é o PULSO abaixo que os deixa correr.
        prontos, para_escrever, _ = select.select(leitura, escrita, [], 0 if vigias else None)
        for v in vigias:
            if v.con in para_escrever:
                v.despeja()
        for s in prontos:
            if s is srv:
                con, _ = srv.accept()
                atende_comando(con)
            elif s is srv_vigia:
                con, _ = srv_vigia.accept()
                v = Vigia(con)
                vigias.append(v)
                manda_lista(forcar=v)
            else:
                v = next((v for v in vigias if v.con is s), None)
                if v is not None:
                    atende_vigia(v)
        if vigias:
            ciclo_vigias()
            ctx._sync(asyncio.sleep(PULSO))
