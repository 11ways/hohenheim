# Recover a server after its disk was replaced

For whoever is awake when it happens. Work from the top; every step says how to see that it worked. No file and no
database needs editing. No app or database whose data is missing starts on an empty folder: it stays stopped and is
named on the attention list of the dashboard until its data is back.

## 0. Is the disk gone, or only away?

Look at the attention list. "The data of the apps on ... is not there" means that Hohenheim sees another disk than the
one the apps' folders were made on, or none.

| What happened | What you do | What starts |
|---|---|---|
| The disk is only disconnected, or did not mount after a restart | Nothing in the panel. Connect or mount it again. | The apps that waited, by themselves, within a minute or two. |
| You put the data on another disk yourself | On the server's page, **The data is on this disk** | The apps whose folders are on it, right away. |
| The disk is broken and replaced, or the server is reinstalled | Steps 1 to 5 below | No app or database that had data on the old disk, until you restore it. |

Not sure? Then press nothing and look for the old disk first. A wrong press loses no data: with the old disk back,
press **The data is on this disk**.

## 1. Get Hohenheim itself running

Skip this step when Hohenheim still runs and only a disk with apps' data was replaced.

1. Install the server as `deploy-native.md` describes, with the same mount points as before where you can.
2. With the service stopped, see which backups of Hohenheim itself there are, and put the newest one back:

       sudo systemctl stop hohenheim
       sudo hohenheim-offline --list-control-plane-backups
       sudo hohenheim-offline --restore-control-plane <file or key>

   The command runs as the user `hohenheim`, who cannot open a file in `/root` or in another closed folder. A file
   you bring yourself goes where that user can read it:

       sudo install -o hohenheim -m 600 <file> /opt/hohenheim/tmp/recovery.zrec
       sudo hohenheim-offline --restore-control-plane /opt/hohenheim/tmp/recovery.zrec
       sudo rm /opt/hohenheim/tmp/recovery.zrec

   A sealed backup asks for its passphrase. A new machine does not know your backup storage yet: copy the newest file
   from it to the machine and give its full path, as above.

   The passphrase is with whoever set it, outside every server: Hohenheim shows it to nobody and it is not in the
   backup. Without it a sealed backup opens nowhere. An installation that keeps a linked server to chosen people makes
   sealed backups only, so there it is always asked.
3. `sudo systemctl start hohenheim`, and sign in to the panel as before.

It worked when the panel shows your apps. They are stopped; that is right.

## 2. Say that the disk is new

1. Open the server from the attention list. If nothing is listed yet, press **Start** on one app that kept data there:
   it is refused, and the server is listed.
2. On the server's page, press **This disk is new and empty** and confirm. An assistant does the same with
   `server_area_set` and `new_storage=true`. Do this for each storage area that was on the old disk.

It worked when the answer says how many apps had data on the old disk. Each of them is on the attention list now, with
the code of its newest backup.

If the place belonged to a pool of disks, make or open the pool first; until then the press is refused and says so.

## 3. Databases first

For each database on the server, open its backups and choose **Restore to a new database** on the newest one. The first
one makes a new database server of the same kind and version, and the others go on it too. The old database server and
its databases stay stopped; leave them until everything works again.

## 4. Then the apps

For each app on the attention list:

1. Open the app, then **Backups**, and choose **Restore into a new app** on the backup it names.
2. If the app used a database, the new app waits, and its page names that database. Attach the one you restored in
   step 3.
3. Deploy the new app, look at it, then give it the address of the old one.

An app that says that no backup is known had none here. Look in the backup storage before you give it up.

## 5. Shared folders

A shared folder that several apps use is not part of any app's backup. An app that waits for one says "waits for a
shared folder".

1. Open the shared folder and press **Make this folder again**. It is empty and starts nothing.
2. Copy its files back from where you keep a copy of them.
3. Start the apps that use it.

## 6. When everything runs

- The attention list names none of the old apps any more once they are deleted. Delete an old app only after the new
  one was looked at; its backups stay.
- Check that each new app and database has a backup schedule and storage, and make one backup now.
