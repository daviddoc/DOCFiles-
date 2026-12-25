#!/bin/bash
# Monta en el equipo de pruebas un SMB y dos FTP. Usuario «prueba», contraseña «clave 1».
set -eu
sudo apt-get update -qq
sudo DEBIAN_FRONTEND=noninteractive apt-get install -y -qq samba vsftpd >/dev/null
python3 -m pip install -q --break-system-packages pyftpdlib pillow
sudo useradd -m prueba || true
echo 'prueba:clave 1' | sudo chpasswd
for d in smb ftp ftp2; do sudo mkdir -p /srv/$d; sudo chown prueba /srv/$d; sudo chmod 777 /srv/$d; done

sudo tee /etc/samba/smb.conf >/dev/null <<'C'
[global]
  server min protocol = SMB2
  map to guest = never
[pruebas]
  path = /srv/smb
  read only = no
  force user = prueba
C
printf 'clave 1\nclave 1\n' | sudo smbpasswd -s -a prueba >/dev/null
sudo systemctl restart smbd

# vsftpd oculta los nombres que empiezan por punto y no tiene MLST.
sudo openssl req -x509 -newkey rsa:2048 -nodes -days 30 -subj /CN=pruebas -keyout /etc/ssl/private/ftp.key -out /etc/ssl/certs/ftp.pem 2>/dev/null
sudo tee /etc/vsftpd.conf >/dev/null <<'C'
listen=YES
listen_ipv6=NO
anonymous_enable=NO
local_enable=YES
write_enable=YES
local_umask=000
local_root=/srv/ftp
chroot_local_user=YES
allow_writeable_chroot=YES
ssl_enable=YES
rsa_cert_file=/etc/ssl/certs/ftp.pem
rsa_private_key_file=/etc/ssl/private/ftp.key
C
sudo systemctl restart vsftpd

cat > /tmp/ftp2.py <<'P'
"""FTP sin cifrar que, como algunos servidores, no deja cambiar el nombre a otro que ya existe."""
import os
from pyftpdlib.authorizers import DummyAuthorizer
from pyftpdlib.filesystems import AbstractedFS, FilesystemError
from pyftpdlib.handlers import FTPHandler
from pyftpdlib.servers import ThreadedFTPServer

class Strict(AbstractedFS):
    def rename(self, src, dst):
        if os.path.exists(dst):
            raise FilesystemError("File exists")
        super().rename(src, dst)

a = DummyAuthorizer()
a.add_user("prueba", "clave 1", "/srv/ftp2", perm="elradfmwMT")
FTPHandler.authorizer = a
FTPHandler.abstracted_fs = Strict
ThreadedFTPServer(("127.0.0.1", 2121), FTPHandler).serve_forever()
P
nohup python3 /tmp/ftp2.py >/tmp/ftp2.log 2>&1 &
sleep 2
ss -ltn | grep -E ':(21|445|2121) '
