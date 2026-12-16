# Preparing a Windows instance template

This is an OPERATOR procedure, not a product feature. Hohenheim provisions a Windows
VM from an image that already exists in the target Incus daemon's own image store
(`image_origin=prepared`); it does not install an operating system. Producing that
image is what this document describes, end to end, with the commands that were
actually run.

The product also installs Windows in the panel, from Microsoft's own unmodified media: see "Installing
Windows 11 in the panel" below. That path needs none of the repacking of steps 1-4: the machine's
`guest_drivers` setting puts its devices on hardware Windows Setup drives without virtio drivers, and
the virtio drivers come from a second drive. What it does not replace is step 6's sysprep and step 7's
publish for a TEMPLATE many tenants are made from (the instance's "Capture as template" action replaces
the hand-run `incus publish`); the unattended answer-file CD of step 4 stays hand work.

## Installing Windows 11 in the panel

Measured on daystrom 2026-12-05 (Incus 7.3) for the parts Incus decides; a Windows 11 install itself
did not fit daystrom's disk and is repeated on the machine that reported the gap.

1. Put the media on the server (the server's Install media tab, or `server_media_set`): Microsoft's
   multi-edition Windows 11 x64 ISO, and the virtio driver disc. A fetch follows up to five
   redirects, each one checked again as a public address, but never one from HTTPS to plain HTTP:
   Fedora's "stable" virtio link does exactly that (`https://fedorapeople.org/.../stable-virtio/virtio-win.iso`
   answers 301 to an `http://` address), so give the versioned file's own HTTPS address instead, for
   example `https://fedorapeople.org/groups/virt/virtio-win/direct-downloads/archive-virtio/virtio-win-0.1.302-1/virtio-win-0.1.302.iso`,
   or upload it. A refused fetch says which hop it stopped at. The server's read (`read SR1`) lists
   each medium: ready with its size, a fetch in flight with how far, a failed one with why.
2. Make the machine (`app_vm_set`, or the panel's new machine form) with:

   | setting | value | why |
   | --- | --- | --- |
   | `image_origin` | `install_media` | an empty machine installed from its drive |
   | `guest_drivers` | `standard` | install media in a USB optical drive, disks on NVMe, a USB tablet for the pointer |
   | `secure_boot` | `true` | Windows 11 asks for it; Microsoft's media boots under it |
   | `tpm` | `true` | Windows 11 asks for a TPM 2.0 (swtpm on the server) |
   | `root_disk_gb` | at least `64` | Windows 11's minimum; 120 is comfortable |
   | `memory_limit_mb` | at least `4096` | Windows 11's minimum |
   | `cpu_limit` | at least `2` | |
   | `guest_agent` | `false` | no Incus agent runs inside Windows |

3. Put the installer in a drive (`app_install_media_set` with the Windows ISO, or the Devices tab's
   "Attach install media"), then the driver disc the same way: each call puts one more ISO in a drive of
   its own (`cdrom`, `cdrom2`); the same ISO twice is refused. The app's read names what sits in each
   drive. The root disk keeps the higher boot priority, so the installer is no longer entered once
   Windows made the disk bootable.
4. Start it and install on its Screen tab. You do not have to press a key or open the firmware's boot
   manager: the disc's "Press any key to boot from CD or DVD" prompt gives you about 3 seconds, and
   Hohenheim answers it on the machine's serial console on the start that reaches it (only while the
   prompt stands, and only on a start with install media in a drive; a disk that boots its own system
   never shows the prompt). For the seconds it watches for the prompt (at most a minute) the Screen tab
   may read "held"; reconnect once the installer shows. Setup reads the ISO from the USB optical drive
   and sees the NVMe disk without any driver; the pointer is a USB tablet, so a click lands where it is
   aimed. The network card stays virtio: load NetKVM from the driver disc (`NetKVM\w11\amd64`) when
   Setup asks for a network, or go on without one. Once it runs, the app's read and its page name its
   address (from its network's lease while no guest agent runs in it).
5. Once Windows runs, run `virtio-win-guest-tools.exe` from the driver disc: it installs the storage,
   network, input and display drivers.
6. Then switch `guest_drivers` to `virtio` and take the ISOs out (`app_install_media_set remove`). The
   machine restarts to take it (the root disk's bus changes only while it is stopped), and Windows boots
   from the virtio disk with the drivers step 5 put in. Do not switch before step 5: Windows without the
   virtio storage driver does not find its own disk.
7. Switch off Fast Startup inside Windows, in an administrator's command prompt: `powercfg /hibernate off`
   (Fast Startup saves the kernel session into the hibernation file, so without hibernation there is none), or
   untick "Turn on fast startup" under Control Panel, Power Options, "Choose what the power buttons do". Do it
   before the first change of `network_mode`, `guest_drivers` or `tpm`, and in a template before step 6's
   sysprep, so every machine made from it boots cold.

Why step 7. Hohenheim's restart of a virtual machine, and the restart a changed `network_mode`, `guest_drivers`
or `tpm` asks, is a shut down through the power button followed by a NEW machine process: measured on daystrom
2026-12-05 (Incus 7.3, `qemu.qmp.log` of the machine), the stop sends `system_powerdown`, waits for the guest to
power off, then `quit`; the start is a new QEMU process (a new pid), so the new hardware is there. A forced stop
(`incus stop --force`, and Hohenheim's own stop once the guest did not power off within its stop grace, 30 seconds
unless the template sets `stop_grace_seconds`) sends `quit` at once: a power cut. A reboot asked INSIDE the guest
keeps the same QEMU process (same pid, a new boot time), so it never takes a changed setting. With Fast Startup on,
Windows answers the power button by logging everyone off and hibernating its kernel, and its next start resumes
that kernel instead of booting it (Microsoft, "Fast startup causes hibernation or shutdown to fail", KB 3211190:
"When Fast Startup is enabled and a user shuts down the computer, all sessions are logged off, and the computer
enters hibernation"; "The Fast Startup setting doesn't apply to Restart"). The machine is new, the Windows inside
is not: its boot time stays, and it may keep the state of hardware it had (on lambik 2026-12-05 a network card
whose address had changed stayed unreachable until it was restarted inside). The host cannot see which happened:
there is no Incus agent in Windows, so the panel says that the machine was shut down and started again, and that a
system with Fast Startup resumes instead. A restart from inside Windows (Start, Restart, or `shutdown /r /t 0`)
always boots cold, but on the machine process it already has. The network card keeps its hardware address through
every such change: Hohenheim pins the address the card has on its definition before rewriting it.


What Incus decides here, measured on daystrom (Incus 7.3; Incus's disk device reference names `io.bus`
as `nvme`, `virtio-blk`, `virtio-scsi` (the default) or `usb`, API extensions `disk_io_bus` and
`disk_io_bus_usb`): `sata` and `ide` are refused; an ISO on `usb` is a USB mass-storage optical drive
(QEMU `usb-bot` with `scsi-cd`) and can be added to a running machine; a root disk's bus changes only
while the machine is stopped ("Cannot apply changes to root disk device while the instance is
running"). Every Incus machine's keyboard and tablet are virtio, also with `image.os=Windows`, and QEMU
only turns a virtio input on once the guest's driver does; Windows Setup therefore points with the
relative PS/2 mouse, whose moves Windows accelerates, and clicks on the screen land hundreds of pixels
off. `guest_drivers=standard` adds a USB tablet (`raw.qemu.conf`), an absolute pointer every system
drives.

The installer's prompt, measured on daystrom 2026-12-05 (Incus 7.3, an empty NVMe root disk with boot
priority 10, the El Torito EFI image of Microsoft's Windows Server 2025 evaluation ISO, the same
`cdboot.efi` every Windows ISO boots through, on a USB drive with priority 5): the firmware fails the
root disk ("Not Found"), starts the disc, and `cdboot.efi` prints "Press any key to boot from CD or DVD"
on the serial console (`incus console`) 3 s after start, one dot every half second, and gives up 3 s
later ("Time out", then PXE over IPv4): that is the "No bootable option or device" an operator met. A
space written to the serial console while the dots run, even 2 s into them, is taken: the boot loader
goes on loading from the disc. An agentless VM's `/1.0/instances/NAME/state` carries the address its
managed network leased it (`incus list` reads the same state), which is what the read and the page show.

Everything below was executed on `daystrom` (Arch, incus 7.3, 3 vCPU, 3907 MB RAM,
40 GiB btrfs pool) on 2026-08-06 and produced a working, generalized Windows Server
2025 Standard Evaluation (Server Core) template. Timings are from that run.

## Why a prepared template rather than an in-panel install

- A Windows guest has no cloud-init. The Linux VM tier's provisioning vocabulary
  (`cloud_init` on the VM kind, `{{KEY}}` substituted from instance variables) has no
  counterpart the guest will read.
- Windows Setup will not see a virtio disk or a virtio NIC unless the drivers are in
  the install media. `distrobuilder repack-windows` injects them into `boot.wim` and
  every `install.wim` index. (The in-panel install above avoids this with
  `guest_drivers=standard` instead; a template built this way keeps the drivers in the image.)
- The product therefore takes the finished image. What a prepared image needs that a
  cloud-init Linux guest does not is DECLARED, never inferred, on the VM kind:
  `image_origin`, `secure_boot`, `guest_agent`. See `IncusVmKind`.

## What you need on the Incus host

`distrobuilder` (3.3.1 here), `wimlib` (`wimlib-imagex`, pulled in by distrobuilder),
`cdrtools`/`cdrkit` for `genisoimage`, and about 20 GiB free on the filesystem holding
the working directory, plus ~25 GiB in the storage pool for the build VM.

```bash
mkdir -p /root/win-template && cd /root/win-template
```

## 1. Download the media

Microsoft publishes Windows Server evaluation ISOs for exactly this purpose. The
`fwlink` below resolved to
`26100.1742.240906-0331.ge_release_svc_refresh_SERVER_EVAL_x64FRE_en-us.iso`.

```bash
curl -L -o win2025-eval.iso 'https://go.microsoft.com/fwlink/p/?linkid=2293312'
curl -L -o virtio-win.iso \
  'https://fedorapeople.org/groups/virt/virtio-win/direct-downloads/stable-virtio/virtio-win.iso'
```

Verified sha256 of the two files used here (the virtio one is the stable pointer,
which resolved to virtio-win-0.1.285; it moves, so treat it as a record of what was
tested, not as a pin to enforce):

```
d0ef4502e350e3c6c53c15b1b3020d38a5ded011bf04998e950720ac8579b23d  win2025-eval.iso
e14cf2b94492c3e925f0070ba7fdfedeb2048c91eea9c5a5afb30232a3976331  virtio-win.iso
```

## 2. Inject the virtio drivers

```bash
distrobuilder repack-windows win2025-eval.iso win2025-incus.iso \
  --drivers virtio-win.iso --windows-version 2k25 --windows-arch amd64
```

About 60 seconds. It mounts both ISOs, modifies `boot.wim` indexes 1-2 and all four
`install.wim` indexes, and regenerates the ISO.

## 3. Make the media boot without a keypress

TRAP, and it costs a whole boot cycle to discover: the repacked media still boots
through `cdboot.efi`, which prints "Press any key to boot from CD or DVD" and, with
nobody to press one, TIMES OUT and falls through to PXE. Observed verbatim on the
VGA console:

```
BdsDxe: failed to start Boot0002 "UEFI QEMU QEMU CD-ROM " ... : Time out
>>Start PXE over IPv4.
```

Windows media ships the fix alongside the problem: `efisys_noprompt.bin` is the same
El Torito FAT image built around `cdboot_noprompt.efi`. Both are exactly 1474560
bytes, so the boot image can be replaced in place rather than by re-mastering a 6 GiB
ISO (which you cannot do casually anyway -- see the UDF note below).

```bash
mkdir -p /mnt/iso && mount -o loop,ro win2025-incus.iso /mnt/iso
cp /mnt/iso/efi/microsoft/boot/efisys_noprompt.bin .
umount /mnt/iso

# Find the LBA of the EFI El Torito boot image, then overwrite it.
python3 - <<'EOF'
import struct
iso = 'win2025-incus.iso'
with open(iso, 'rb') as f:
    for sector in range(16, 25):
        f.seek(sector * 2048)
        d = f.read(2048)
        if d[:7] == b'\x00CD001\x01' and b'EL TORITO' in d:
            catalog = struct.unpack('<I', d[71:75])[0]
            f.seek(catalog * 2048)
            c = f.read(2048)
            # offset 96 is the EFI (platform 0xef) section entry
            print('efi boot image LBA:', struct.unpack('<I', c[104:108])[0])
            break
EOF
# LBA was 1688 here; 1474560 bytes = 720 ISO sectors.
dd if=efisys_noprompt.bin of=win2025-incus.iso bs=2048 seek=1688 count=720 conv=notrunc
dd if=win2025-incus.iso bs=2048 skip=1688 count=720 status=none | cmp - efisys_noprompt.bin \
  && echo PATCH-VERIFIED
```

DO NOT try to add `autounattend.xml` to this ISO instead of using a second CD. A
Windows install ISO is UDF-primary (`install.wim` is 5.27 GB, which ISO 9660 cannot
hold in one extent), and `xorriso` only edits the ISO 9660/Joliet trees. The file
appears in `xorriso -find` and is invisible to Windows. It also discards the El
Torito boot record on commit.

## 4. Build the answer-file CD

WARNING about the checked-in answer files: both carry the literal administrator
password `Hohenheim!Tpl1` in plain text, because an unattended install has nowhere else
to put it. That is a THROWAWAY value for a lab template. Change it before building any
template a tenant will touch, and treat the resulting image as holding a known
credential until you do.

Two findings shaped this file, both of them a full boot cycle each to establish:

- **`<DiskConfiguration>` is fatal on Server 2025.** The classic element makes the
  redesigned Setup fail immediately with `Error code: 0x80070002 - 0x40030`, before
  it writes a partition table (verified: the disk still had no GPT). Partition with
  `RunSynchronous` + `diskpart` instead. A minimal answer file with only
  `Microsoft-Windows-International-Core-WinPE` proved the file itself was being read
  correctly, which is what isolated this.
- **Use `/IMAGE/INDEX`, not `/IMAGE/NAME`.** Setup's image picker displays
  "Windows Server 2025 Standard Evaluation" while the WIM's internal name is
  "Windows Server 2025 SERVERSTANDARDCORE"; index 1 is unambiguous. (This was not
  the cause of the error above, but it is the safer spelling.)

Ruled out along the way, so nobody re-walks them: the second CD-ROM device itself
(a dummy ISO with no answer file installs fine), the `<ProductKey>` element, and the
`Microsoft-Windows-TerminalServices-*` components.

The file that produced this template is checked in at
`docs/windows-template/autounattend.xml` -- copy it, change the password, and skip the
description below unless something breaks. It contains:

- `windowsPE`: `Microsoft-Windows-International-Core-WinPE` (locales) and
  `Microsoft-Windows-Setup` containing, IN THIS ORDER (the component's children are a
  schema SEQUENCE), `ImageInstall` (`/IMAGE/INDEX` = 1, `InstallTo` disk 0 partition
  3), `RunSynchronous`, `UserData` (`AcceptEula`). The `RunSynchronous` block is nine
  commands: eight `cmd /c echo <line> >> X:\dp.txt` writing the diskpart script, then
  `cmd /c diskpart /s X:\dp.txt`. The script is:

  ```
  select disk 0
  clean
  convert gpt
  create partition efi size=256
  format quick fs=fat32 label=System
  create partition msr size=16
  create partition primary
  format quick fs=ntfs label=Windows
  ```

- `specialize`: `Microsoft-Windows-Shell-Setup` with `ComputerName` and `TimeZone`.
- `oobeSystem`: `Microsoft-Windows-Shell-Setup` with `UserAccounts` /
  `AdministratorPassword`, the `OOBE` hide flags, `AutoLogon`, and
  `FirstLogonCommands` that enable RDP (`fDenyTSConnections=0`, the "remote desktop"
  firewall group, an explicit 3389 inbound rule, an inbound ICMPv4 rule for
  reachability probes, `sc config TermService start= auto`, `net start TermService`).

RDP is enabled through `FirstLogonCommands` rather than the
`Microsoft-Windows-TerminalServices-*` components deliberately: the registry write is
one less thing that can go missing from a component manifest.

```bash
genisoimage -quiet -J -r -V UNATTEND -o unattend.iso unattend/
```

## 5. Install

```bash
incus init --empty --vm winbuild -c limits.cpu=3 -c limits.memory=2560MiB -d root,size=24GiB
incus config device add winbuild install  disk source=/root/win-template/win2025-incus.iso
incus config device add winbuild unattend disk source=/root/win-template/unattend.iso
# The firmware only lists a CD that carries a boot.priority. Give the DISK the higher
# priority: while it is blank the firmware falls through to the CD, and the moment
# Windows makes it bootable the installer stops being re-entered from the CD.
incus config device set winbuild root    boot.priority=10
incus config device set winbuild install boot.priority=5
incus start winbuild
```

Do NOT give the install CD the higher priority. It boots the CD again after the
first-phase reboot and Setup stops on "It looks like you started an upgrade and booted
from installation media", which no answer file covers. If you have to restart an
install, wipe the disk first (`dd if=/dev/zero of=<pool>/virtual-machines/winbuild/root.img
bs=1M count=200 conv=notrunc`), or Setup finds the leftover `$Windows.~BT` and asks
the same question.

Secure Boot: left at the incus default (ON). Microsoft-signed Windows media boots
under it. This is why `secure_boot` is a declared setting on the VM kind rather than
the hardcoded `false` the Linux catalog images need. No TPM was attached and none is
needed -- Windows Server 2025 has no TPM requirement (Windows 11 client does).

Watch it without any client software; the daemon renders the framebuffer for you:

```bash
incus query /1.0/instances/winbuild/console?type=vga --raw > shot.png
```

About 22 minutes on this host, unattended, from `incus start` to a logged-in SConfig
screen. Verify:

```bash
incus list winbuild -c ns4      # an IPv4 lease means the virtio NIC works
timeout 5 bash -c '</dev/tcp/<ip>/3389' && echo "RDP open"
```

## 6. Generalize

A template that is not generalized clones the same SID and computer name into every
tenant. Sysprep it, with an answer file so each clone finishes OOBE by itself instead
of stopping at a password prompt no one can answer.

There is no incus guest agent for Windows, so there is no `incus exec` here. The
build VM's own WinRM (SConfig reports "Remote management: Enabled", port 5985) is the
lane, from the host:

```bash
python3 -m venv /root/winrmenv && /root/winrmenv/bin/pip install pywinrm requests_ntlm
```

Push `docs/windows-template/sysprep-unattend.xml` to
`C:\Windows\System32\Sysprep\unattend.xml` (base64 in chunks over WinRM; a single
oversized WinRM command fails). It contains:

- `generalize`: `Microsoft-Windows-PnpSysprep` with `PersistAllDeviceInstalls=true`,
  so the injected virtio drivers survive (the target hardware is the same qemu).
- `specialize`: `ComputerName` of `*` (a random name per clone -- incus refuses a
  second NIC on the primary network over an instance DNS-name conflict, so identical
  names across tenants are a real hazard), `TimeZone`.
- `oobeSystem`: the same `UserAccounts` / `OOBE` / `AutoLogon` / `FirstLogonCommands`
  RDP block as the install answer file. Setting `AdministratorPassword` is also what
  re-enables the built-in Administrator, which generalize disables.

Then:

```bash
# via WinRM, as Administrator
Start-Process -FilePath C:\Windows\System32\Sysprep\sysprep.exe `
  -ArgumentList '/generalize','/oobe','/shutdown','/quiet',`
                '/unattend:C:\Windows\System32\Sysprep\unattend.xml'
```

Sysprep takes several minutes on this host and powers the VM off when done. Wait for
`incus list winbuild -c s` to read STOPPED -- do not force-stop it.

## 7. Publish the image

```bash
incus config device remove winbuild install
incus config device remove winbuild unattend
incus publish winbuild --alias win2025-core --compression zstd \
  description="Windows Server 2025 Standard Eval (Core), virtio + RDP, sysprepped"
incus image list win2025-core
```

The alias is what the product's instance settings name. Publishing is per DAEMON:
an image published on one host is not on another. Repeat step 7 against each host, or
`incus image export` / `incus image import` the tarball, and keep the alias identical
so one approved template serves every host.

Delete the build VM and the working files when you are done; the ISOs are 13 GiB.

```bash
incus delete winbuild
rm -rf /root/win-template
```

## 8. Declare it in hohenheim

Create an instance template of kind `hohenheim:incus_vm` and approve it (an
unapproved template is not tenant-selectable, and `InstanceImagePolicy` authorises a
tenant's image only against an approved template's kind + image + tag + origin).
Settings:

| setting | value | why |
| --- | --- | --- |
| `image` | `win2025-core` | the alias published in step 7 |
| `image_origin` | `prepared` | resolve in the daemon's own image store, never fetch |
| `secure_boot` | `true` | Microsoft-signed media; the Linux default of `false` is wrong here |
| `guest_agent` | `false` | there is no incus guest agent for Windows |
| `cloud_init` | empty | a stock Windows image reads nothing from the config drive |
| `memory_limit_mb` | at least `2048` | |

`image_origin=prepared` is checked before the daemon is asked to create anything: a
missing alias is refused by name rather than surfacing as a generic create failure.
`guest_agent=false` makes any exec-driven operation (template install script, app
update) refuse by name instead of waiting out the 600-second agent-ready window and
reporting a timeout as if the guest were broken.

## Windows 11, with a graphics card of the server

Windows 11 asks more of a machine than Windows Server 2025: two cores, 4 GB of memory, 64 GB of disk, UEFI with
Secure Boot, and a TPM 2.0. Every one of them is a value or a setting the virtual machine kind already has; there is
no Windows 11 switch.

| setting | value | why |
| --- | --- | --- |
| `tpm` | `true` | Windows 11 refuses to install without a TPM 2.0; Incus runs one `swtpm` per machine (the server needs the program, and the setting changes only while the machine is stopped) |
| `secure_boot` | `true` | as for Windows Server: Microsoft-signed media |
| `legacy_bios` | `false` | Windows 11 starts through UEFI only |
| `cpu_limit` | `2` or more | the least Windows 11 installs on |
| `memory_limit_mb` | `4096` or more | the least Windows 11 installs on |
| `root_disk_gb` | `64` or more | the least Windows 11 installs on |
| `guest_system` | `windows` | Incus then keeps the guest's clock in local time, as Windows expects |

Incus treats a guest as Windows (the clock in local time, its own handling of the guest's IOMMU) when the
instance's `image.os` starts with `Windows`. A machine whose `guest_system` is `windows` is given
`image.os=Windows` (written when stated, never taken away); one that states nothing keeps what its image's `os`
property gave it, and an imported disk or install media gives none. Measured on daystrom 2026-12-16 (Incus 7.3): with
it the machine starts with `-rtc base=<local time>`, without it in UTC; the Hyper-V enlightenments are the same
either way (`-cpu host,hv_passthrough` on every x86 machine).

A graphics card of the server is given AFTER Windows is installed: install the card's driver over the Screen tab or
remote desktop, and from then on the card's own outputs show the desktop while the Screen tab keeps its virtual
display beside it (from memory; to be seen on the real machine). Give the card on the machine's Devices tab, or with
`app_device_set kind=gpu device=pci:<address>`; the card the server draws its own screen on is given whole too, and
then reaches the machine only after the server's restart, which its page asks (the server leaves that card alone
from its next start; its built-in screen then belongs to the machine). A keyboard and a mouse at the machine itself
are USB devices given the same way. A machine that holds a card of its server cannot move to another server until
the card is taken back.

## What the product gives a Windows tenant, and what it does not

- Provisioning from the prepared image under the quota ledger, with owner labels, the
  image-fingerprint pin, and the shared isolation ACL verified in the host KERNEL.
- The VM screen console (zenit-kvm over the VM's SPICE server). This is
  hypervisor-side and is the ONLY way in when the guest has no network, no drivers or
  a failed boot -- exactly the Windows failure modes. RDP is guest-side and is not a
  substitute for it.
- No `incus exec`, so no install script, no app update, no in-guest file operations.
  Every one of those refuses by name.
- Nothing writes into the guest. If a tenant needs per-instance configuration inside
  Windows, the image must carry cloudbase-init and the template must declare the
  `cloud_init` text; that combination is untested here.
