'use strict';
// Pont vocal Citizen : des bots Discord qui font entendre dans un salon vocal les joueurs PC proches.
// Lancé et piloté par le mod Citizen Discord (liaison locale 127.0.0.1).
const net = require('net');
const { PassThrough } = require('stream');
const { Client, GatewayIntentBits, Options } = require('discord.js');
const {
  joinVoiceChannel, createAudioPlayer, createAudioResource, StreamType,
  NoSubscriberBehavior, VoiceConnectionStatus, entersState, getVoiceConnection,
} = require('@discordjs/voice');

const tokens = JSON.parse(process.env.CITIZEN_TOKENS || '[]');
const guildId = process.env.CITIZEN_GUILD;
const port = Number(process.env.CITIZEN_PORT);
const FRAME = 3840; // 20 ms de PCM 48 kHz stéréo 16 bits

const bots = [];
let socket = null;

function send(obj) {
  if (!socket || socket.destroyed) return;
  const body = Buffer.from(JSON.stringify(obj), 'utf8');
  const head = Buffer.alloc(5);
  head.writeUInt8(1, 0);
  head.writeUInt32BE(body.length, 1);
  socket.write(Buffer.concat([head, body]));
}

function log(text) {
  send({ type: 'log', text: String(text) });
}

function stopVoice(bot) {
  if (bot.stream) {
    bot.stream.end();
    bot.stream = null;
  }
  if (bot.player) {
    bot.player.stop(true);
    bot.player = null;
  }
  const c = getVoiceConnection(guildId, bot.group);
  if (c) c.destroy();
  bot.channel = null;
}

async function join(bot, channelId) {
  if (bot.channel === channelId) return;
  stopVoice(bot);
  const guild = bot.client.guilds.cache.get(guildId);
  if (!guild) {
    log(`bot ${bot.index + 1} : pas sur le serveur Discord (invite-le)`);
    return;
  }
  bot.channel = channelId;
  const connection = joinVoiceChannel({
    channelId,
    guildId,
    group: bot.group, // une connexion par bot
    adapterCreator: guild.voiceAdapterCreator,
    selfDeaf: true,
    selfMute: false,
  });
  const stream = new PassThrough({ highWaterMark: FRAME * 25 });
  const player = createAudioPlayer({
    behaviors: { noSubscriber: NoSubscriberBehavior.Play, maxMissedFrames: Number.MAX_SAFE_INTEGER },
  });
  player.on('error', (e) => log(`bot ${bot.index + 1} lecture : ${e.message}`));
  player.play(createAudioResource(stream, { inputType: StreamType.Raw }));
  connection.subscribe(player);
  bot.stream = stream;
  bot.player = player;
  connection.on(VoiceConnectionStatus.Disconnected, async () => {
    try {
      await Promise.race([
        entersState(connection, VoiceConnectionStatus.Signalling, 5000),
        entersState(connection, VoiceConnectionStatus.Connecting, 5000),
      ]);
    } catch {
      if (bot.channel === channelId) {
        stopVoice(bot);
        send({ type: 'left', bot: bot.index });
      }
    }
  });
  try {
    await entersState(connection, VoiceConnectionStatus.Ready, 20000);
    send({ type: 'joined', bot: bot.index, channel: channelId });
  } catch (e) {
    log(`bot ${bot.index + 1} : connexion vocale impossible (${e.message})`);
    stopVoice(bot);
    send({ type: 'left', bot: bot.index });
  }
}

function onCommand(msg) {
  const bot = bots[msg.bot];
  if (msg.type === 'join' && bot) join(bot, msg.channel).catch((e) => log(e.message));
  else if (msg.type === 'leave' && bot) stopVoice(bot);
  else if (msg.type === 'stop') process.exit(0);
}

function onAudio(index, pcm) {
  const bot = bots[index];
  if (bot && bot.stream && bot.stream.writableLength < FRAME * 20) bot.stream.write(pcm);
}

let connected = false;
let attempts = 0;

function connectBridge() {
  attempts++;
  socket = net.connect(port, '127.0.0.1');
  socket.on('connect', () => { connected = true; });
  let buffer = Buffer.alloc(0);
  socket.on('data', (chunk) => {
    buffer = Buffer.concat([buffer, chunk]);
    while (buffer.length >= 5) {
      const type = buffer.readUInt8(0);
      const len = buffer.readUInt32BE(1);
      if (buffer.length < 5 + len) break;
      const body = buffer.subarray(5, 5 + len);
      buffer = buffer.subarray(5 + len);
      if (type === 1) {
        try { onCommand(JSON.parse(body.toString('utf8'))); } catch (e) { log(e.message); }
      } else if (type === 2 && body.length > 1) {
        onAudio(body.readUInt8(0), body.subarray(1));
      }
    }
  });
  // le mod s'arrête : le pont aussi
  socket.on('close', () => { if (connected) process.exit(0); });
  socket.on('error', (e) => {
    if (connected) process.exit(0);
    console.error(`Liaison avec le serveur impossible (127.0.0.1:${port}) : ${e.code || e.message}`);
    if (attempts < 10) setTimeout(connectBridge, 1000);
    else process.exit(3);
  });
}

async function main() {
  connectBridge();
  tokens.forEach((token, index) => {
    const client = new Client({
      intents: [GatewayIntentBits.Guilds, GatewayIntentBits.GuildVoiceStates],
      makeCache: Options.cacheWithLimits({ MessageManager: 0, PresenceManager: 0, ReactionManager: 0, GuildMemberManager: 0 }),
    });
    const bot = { index, client, group: `citizen-${index}`, channel: null, stream: null, player: null };
    bots[index] = bot;
    client.once('ready', () => send({ type: 'ready', bot: index, id: client.user.id, name: client.user.username }));
    client.login(token).catch((e) => log(`bot ${index + 1} : connexion refusée (${e.message})`));
  });
}

main();
