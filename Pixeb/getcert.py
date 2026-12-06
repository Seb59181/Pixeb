# Récupère, au moment du build, le certificat d'écran de voiture publié dans le
# projet libre aasdk, et l'écrit en PEM pour Pixeb (il n'est pas stocké dans le dépôt).
import re, sys, urllib.request
URL = "https://raw.githubusercontent.com/f1xpl/aasdk/master/src/Messenger/Cryptor.cpp"
src = urllib.request.urlopen(URL, timeout=30).read().decode("utf-8")
def pem(kind):
    m = re.search(r"-----BEGIN " + kind + r"-----(.*?)-----END " + kind + r"-----", src, re.S)
    if not m:
        sys.exit("introuvable : " + kind)
    body = re.sub(r"[^A-Za-z0-9+/=]", "", m.group(1).replace("\\n", ""))
    lines = [body[i:i + 64] for i in range(0, len(body), 64)]
    return "-----BEGIN %s-----\n%s\n-----END %s-----\n" % (kind, "\n".join(lines), kind)
open(sys.argv[1], "w").write(pem("CERTIFICATE"))
open(sys.argv[2], "w").write(pem("RSA PRIVATE KEY"))
print("certificat récupéré")
