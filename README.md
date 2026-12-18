# Routeput Websocket Messaging and Property Change Server

## Table of Contents
1. [Introduction](#introduction)
2. [Basic Usage](#usage)
3. [Javascript Library](#javascript)
4. [Packet Structure](#packet)

## Introduction

I found myself constantly needing a Websocket server that handles JSON packets and distributes them to other clients, or specific clients. Solutions like pusher and pubnub just seemed like overkill, and i'm not a fan of relying on too many outside services. This project is my attempt at making a simple, lightweight and fast Websocket Server for my many-to-one, and many-to-many messaging needs.

Every message contains its an object field called "__routeput" which provides all the routing information. This makes it easy for objects to traverse other protocols and services without losing the message's source, destination, and channel.

Another way to think of the message is like a piece of mail, "__routeput" is the envelope with the return address and destination.

**What about the name?**

Routeput got it's name from the idea of PUTting the ROUTE information directly into the JSON object.

**Under the hood**
1. This server was written in Java using GraalVM and native-image.
2. Jetty is used for all websocket management and API interfaces
3. org.json is used for JSON object management

## Usage

### Java binary pipes

`RoutePutOutputStream(channel, pipeNumber)` sends binary frames on a numbered pipe.
Set its source and target IDs when routing between specific clients. Bulk writes
are buffered atomically instead of being split into 256-byte frames; writes reaching
256 bytes flush immediately, smaller writes auto-flush within 1.5 seconds.
Explicit `flush()` sends pending bytes only. `close()` flushes pending data and
terminates the daemon auto-flush worker; writes after close throw `IOException`.

On a `RoutePutClient`, use `RoutePutOutputStream(client, channel, pipeNumber)`: frames
are sent through the client instead of routed by the local channel, which only
delivers frames that have a target ID. Without a target, the server then
broadcasts each frame to the channel's other members.

`RoutePutInputStream(pipeNumber)` consumes matching binary messages supplied to
its `onMessage` method. Callers must filter source, target and channel themselves
and close the input when their protocol signals EOF. Its receive buffer is 512 KiB;
bound frame sizes and use application-level acknowledgments/backpressure rather
than sending unbounded data to a slow reader. Pipe numbers multiplex streams but
do not implement connection establishment, EOF signaling or flow control.

### Shared Java client blob storage

Java clients use the directory named by the `ROUTEPUT_BLOBROOT` environment variable
when it is non-empty. Otherwise they use a private temporary directory that is
deleted when the JVM exits. Shared storage is never deleted on client shutdown.
An explicit `BLOBManager.init(settings)` still takes precedence over either client
default. An unusable shared path causes initialization to fail, rather than silently
switching to temporary storage.

The server uses an explicit `blobStorageRoot` setting first, then a nonblank
`ROUTEPUT_BLOBROOT` environment variable, and finally `./blob/`.

Point `ROUTEPUT_BLOBROOT` at the local server's `blobStorageRoot` to let
`client.getBlob(...)` return files already stored there without copying or fetching
them over the connection. This does not change the blob protocol or browser clients.

Both Debian packages add `ROUTEPUT_BLOBROOT="/usr/share/routeput/blob"` to
`/etc/environment` on installation unless a value is already configured. Log in
again to inherit it; existing sessions and separately managed services need the
variable exported explicitly. If the server uses a custom `blobStorageRoot`, update
the variable to that same absolute path. Client users also need filesystem access
(the package's `/usr/share/routeput` directory is restricted to the `routeput` user
and group). Purging the package removes its default environment entry.

### Property-filtered routing

Set `__routeput.where` to an object matching recipient session properties.
Matching local endpoints receive a copy with their `dstId` set. When multiple
matching remote members share a relay, that link receives one untargeted copy
with `where` retained, even if the relay itself does not match. The receiving
environment filters and targets its local deliveries; a matching Java relay
also receives one targeted application callback, while an unmatched relay
only forwards the packet.

Matching siblings on the source link still receive targeted copies instead of
an untargeted broadcast back to the sender. Explicit `dstId` takes precedence
over `where`. HTTP API children remain individually filtered and targeted,
since polling queues are endpoints rather than downstream routing environments.
Ordinary broadcasts without `where` are unchanged.

### Channel logs

Channel logging is enabled by default (set the channel's `log` property to `false`
to disable message logging). Logs are written to
`channel/<channelName>/channel.YYYY-MM-DD.log`, using the server's local timezone.
The writer rolls over at midnight and appends to the same day's file after a restart.

On startup and once per day, Routeput removes dated logs older than today plus the
previous six calendar days, including logs belonging to inactive channels. Existing
`channel.log` files are renamed to `channel.YYYY-MM-DD.legacy.log` using their
last-modified date, without copying their contents, and follow the same retention
rule. Existing archives are never overwritten; migration or cleanup failures are
reported to standard error. Other files in channel folders are left untouched.
Retention limits age, not disk usage: a busy channel can still generate a large
log within a single day.

Whole channel folders are destroyed when nothing inside them has been modified for
`channelStorageTimeout` seconds (default `30 * 24 * 60 * 60` = 30 days; set to `0`
to disable). A channel that is currently live in memory is never destroyed, and
going idle or shutting down rewrites its `properties.json`, so the timeout is
measured from a channel's last activity.

What do routeput messaages look like? You decide! The server is designed to route JSON objects as messages. These messages can be any custom json object you need, the server just adds its own little routing field called "__routeput"

Imagine the following simple object
```json
{
  "hello": "world"
}
```

After entering the routeput server it will be delievered to recipients slightly modified.
```json
{
  "hello": "world",
  "__routeput": {
    "srcId": "VWbFlzwFVa",
    "channel": "myChannel"
  }
}
```

On the recieving end the "__routeput" field lets the recipient know more information about how the packet was handled by routeput. The "__routeput" field is always added to the root of the object, and can easily be ignored by your code unless you would like to take advantage of some of the advanced features of routeput.

**__routeput fields**

Inside the "__routeput" field there are two fields you can always expect
 * channel - The channel the packet was sent on, think of this as a way to seperate different applications or groups on a single server
 * srcId - Who transmitted this packet

**Lets try something**

After installing Routeput the server will launch by default on port 6144. by default all websockets should be formed to http://127.0.0.1:6144/channel/channelName/ (replacing channelName with your custom channel)

Once you connect you will receive a packet from the server that looks like this:
```json
{
  "__routeput": {
      "srcId": "VWbFlzwFVa",
      "channel": "channelName",
      "type": "connectionId",
      "channelProperties": {},
      "connectionId": "VWbFlzwFVa",
      "properties": {}
    }
}
```
this is a "connectionId" packet (denoted by the "type" field inside "__routeput") and will be received by any client connecting to the Websocket. Whenever the "type" field is present in a message, chances are this is a special message. In all client libraries these packets are usually absorbed and managed internally.

Upon connecting every client is assigned a ten-digit case-sensitive alphabetic key to identify the connection. This key is important it will be the mailing address for your connection inside the network. These IDs are also not persistent, upon every reconnection it should be assumed that this id changed. 

The important thing to note is your connectionId which is "VWbFlzwFVa" in the provided example.

**Multiple Connections**

OK! So now lets form a second connection as well to the same endpoint. As soon as this happens, the second connection receives the same welcome packet, and another packet.

```json
{
  "__routeput": {
      "srcId":"VWbFlzwFVa",
      "channel":"channelName",
      "type":"ConnectionStatus",
      "connected":true,
      "properties":{}
    }
}

```
"ConnectionStatus" messages are another type of message generated by the server. This packet lets you know whenever someone joins or exits the channel. When a member joins they will receive a "ConnectionStatus" packet for every other member already joined, and the other members will receive a packet for the user that just joined. 

If you go back to connection 1 you will see they received a message that connection 2 joined. This eliminates the need to implement any of your own connection tracking logic. "srcId" will always represent the "connectionId" of the client joining or leaving.

Now that we have two connections lets try sending some of our own messages....

From the first connection lets sent the message:

```json
{
  "hello": "world"
}
```

The Second Connection Receives:

```json
{
  "hello": "world",
  "__routeput": {
    "srcId": "VWbFlzwFVagMUldXGhZFABlH",
    "channel": "ANYTHING"
  }
}
```

As you can see an additional field called "__routeput" was added to the object. The server always knows your connectionId and channel, so there is no need to add this information to packets sent directly to the server. Also note the lack of a "type" field, one of the main ways to tell your messages from ones auto-generated by the server is the presence of the "type" field.

## Targeted Messages

In order to send a message directly to another client (instead of the entire channel) you must know it's connectionId which can be obtained from "ConnectionStatus" messages

Example Targeted Message:
```json
{
  "__routeput": {
    "dstId": "PXpoTFSfxnAqzjoEyyMrLWuD"
  }
  "hello": "world"
}
```

## JavaScript

Routeput is designed to work with a javascript powered front-end, below is a simple implementation example. Please note that all transmitted messages must be objects. routeput.js is provided in the root of your routput server. (ex: http://127.0.0.1:6144/routeput.js)

this library provides the following classes:
  * RouteputConnection - represents your connection to the routeput server
  * RouteputChannel - represents a channel object (most interaction will be using this class.)
  * RouteputRemoteSession - represents another user/connection occupying a channel.


Simple Example
```javascript
var routeput = new RouteputConnection("myChannel");

// Turn on console debugging
routeput.debug = true;

// Listen for any messages on the default channel you connected with ("myChannel" above)
routeput.defaultChannel.onmessage = function (member, jsonObject) {
  var routeputMeta = jsonObject.__routeput;
  var channel = routeputMeta.channel;
	console.log("Received Message on " + channel);
};


// Fired after the connection is negotiated with the routeput server
routeput.onconnect = function () {
	routeput.defaultChannel.transmit({"hello": "world"});
};

```
In the example above, we form a connection to the channel "myChannel" and listen for any messages. After connecting we transmit the object {"hello": "world"}

## Packet

The "__routeput" field is the only part of routeput that actually matters! This determines everything about how a message will be handled by a server or client.


Here is an example of a more complicated message
```json
{
  "age": 37,
  "username": "brian",
  "profile": {
    "hair": "brown and grey",
    "eyes": "brown"
  },
  "__routeput": {
    "srcId": "VWbFlzwFVagMUldXGhZFABlH",
    "dstId": "aSDFAafAFreVAVsfargEtyhe",
    "channel": "ANYTHING",
    "echo": true,
    "setChannelProperty": { "last_user": "username" },
    "setSessionProperty": { "user_age": "age" }
  }
}
```

In the above example you will notice some fields beyond just "srcId", "dstId", and "channel", there are many optional fields that cause slightly different handling of a message. For instance, normally a message is only received by the other members of a channel in the example above "echo": true tells the server to send this packet back to the client that sent it as well as the other members of the channel. This is useful if you would like to compensate for network lag to ensure the sender and recipients all get the event at the same time.

**What about setChannelProperty and setSessionProperty**

In order to simplify things, i decided to keep the property system simple and embeded with messages, often times i found myself passing a message with fields that i wanted to assign to persistant properties. In the example above I set the channel property "last_user" based on the message's "username" field.

Both setProperty methods take a dictionary of the property names you wish to assign, along with a string representing the location in the message of the value. If i wanted to assign something inside the "profile" object it might look like this:

```json
"setSessionProperty": { "user_hair": "profile.hair" }
```