# PairPad

Write code together in the browser. Open a room, share its code, and everyone edits the same file live.

![Two people in a PairPad room, with shared code, program output and chat](docs/room.png)

## What it does

- Live shared editor. If two people type at once, both changes are kept.
- The host decides who can edit and who can only read.
- Room chat, saved with the room.
- Run Java, Python, JavaScript, C or C++ with your own input, using a [Piston](https://github.com/engineer-man/piston) server.
- Download the code, leave a room, or disband it.

## Run it

You need Java 17+, Maven and Docker.

```bash
cp .env.example .env        # then set DB_PASSWORD in .env
docker compose up -d        # starts MySQL and Redis
set -a; source .env; set +a
mvn compile exec:java
```

Open http://localhost:8080. To try it alone, use a normal window and a private window with two accounts.

The Run button needs `RUNNER_URL`. Everything else works without it.

## How it works

Java 17, embedded Tomcat (Servlets and WebSockets), MySQL, Redis and plain JavaScript.

| File | Job |
| --- | --- |
| `App` | Starts the server and connects the parts |
| `AuthServlet`, `UserStore` | Accounts and login |
| `RoomServlet`, `RoomStore` | Creating, joining and managing rooms |
| `RoomSocket` | One WebSocket connection |
| `RoomHub` | Connects people to live rooms, checks access and saves the code |
| `LiveStore` | Holds the official code of open rooms, in memory or in Redis |
| `LiveRoom` | The people on this server who have one room open |
| `merge.js` | Merging your typing with someone else's |

### Two people typing at once

The server keeps the only official copy of the code, with a version number. Every edit says which version it started from.

1. If that version is still current, the server accepts the edit, adds one to the version and sends the new code to everyone else.
2. If someone else got in first, the server refuses the edit.
3. The refused browser has already received the newer code. It merges its own change into it and sends again.

It is the same idea as `git pull --rebase` before a push. If both people change the same place, both pieces of text are kept.

I chose this over operational transforms because it is much smaller and suits small rooms. The cost is sending the whole file on each edit, so files are limited to 200,000 characters.

### More than one server

With `REDIS_URL` set, two people in one room can be connected to different servers.

- Redis holds the official code. A small Lua script checks the version and changes the code in one step, so two servers can never both accept an edit.
- The same script publishes the accepted edit. Every server listens and passes it to its own people.
- If a server loses Redis, people keep typing. When it comes back, everyone gets the current code and their typing is merged in.

Logins are kept in each server's memory, so a load balancer must send one person to the same server each time (sticky sessions).

Try it: start a second copy with `PORT=8081 mvn exec:java` and open the same room on both ports.

### Security

- Passwords are stored as BCrypt hashes. Five wrong tries lock a login for a minute.
- WebSocket messages never say who you are. The server takes that from your login.
- Edit access is checked on the server for every edit, not only hidden in the page.
- Requests and WebSocket connections started by other websites are refused.
- Code runs in Piston's sandbox, never on the PairPad server.

## Tests

```bash
mvn test                                   # server
node --test src/test/js/merge.test.mjs     # merging (Node 20+)
```

The server tests start the real server and talk to it over HTTP and WebSockets. They use an in-memory database on your machine, and MySQL and Redis on GitHub. The two-server test needs `TEST_REDIS_URL`.

## Limits

- Code is saved to MySQL every 3 seconds. Without Redis, up to 3 seconds of typing can be lost if the server crashes.
- Accounts have no email, so there is no password reset.
- Creating accounts and running code are not rate limited yet.
