#!/bin/sh
# Gera o certificado do projetor. A chave da CA é apagada no fim: quem confiar em ca.crt no celular
# confia só no certificado emitido aqui, que vale apenas para este IP, e nunca mais se emite outro com ela.
# Se o IP do projetor mudar, rode de novo, recompile e reinstale ca.crt no celular.
set -e
cd "$(dirname "$0")"
IP="${1:?uso: certs/gerar.sh <ip-do-projetor>}"
D=$(mktemp -d)
openssl req -x509 -newkey rsa:2048 -nodes -sha256 -days 3650 -keyout "$D/ca.key" -out ca.crt \
  -subj "/CN=Projetor TD95 Pro Auto Ajuste/O=Auto Ajuste" \
  -addext "basicConstraints=critical,CA:TRUE,pathlen:0" -addext "keyUsage=critical,keyCertSign,cRLSign" \
  -addext "nameConstraints=critical,permitted;IP:$IP/255.255.255.255,permitted;DNS:projetor.local" 2>/dev/null
openssl req -newkey rsa:2048 -nodes -sha256 -keyout tls.key -out "$D/tls.csr" -subj "/CN=$IP/O=Auto Ajuste" 2>/dev/null
cat > "$D/ext" <<X
basicConstraints=critical,CA:FALSE
keyUsage=critical,digitalSignature,keyEncipherment
extendedKeyUsage=serverAuth
subjectAltName=IP:$IP,DNS:projetor.local
authorityKeyIdentifier=keyid
subjectKeyIdentifier=hash
X
openssl x509 -req -sha256 -days 800 -in "$D/tls.csr" -CA ca.crt -CAkey "$D/ca.key" -CAcreateserial -CAserial "$D/ca.srl" -extfile "$D/ext" -out tls.crt 2>/dev/null
openssl pkcs12 -export -inkey tls.key -in tls.crt -certfile ca.crt -name autoajuste -passout pass:autoajuste \
  -keypbe PBE-SHA1-3DES -certpbe PBE-SHA1-3DES -macalg sha1 -out ../assets/tls.p12
cp ca.crt ../assets/ca.crt
rm -rf "$D"
chmod 600 tls.key ../assets/tls.p12
