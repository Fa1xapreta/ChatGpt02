package net.sf.l2j.gameserver.instancemanager.offlinefarm;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ThreadLocalRandom;
import java.util.logging.Level;
import java.util.logging.Logger;

import net.sf.l2j.gameserver.ThreadPoolManager;
import net.sf.l2j.gameserver.ai.CtrlIntention;
import net.sf.l2j.gameserver.cache.HtmCache;
import net.sf.l2j.gameserver.datatables.ItemTable;
import net.sf.l2j.gameserver.geoengine.GeoData;
import net.sf.l2j.gameserver.geoengine.PathFinding;
import net.sf.l2j.gameserver.instancemanager.ZoneManager;
import net.sf.l2j.gameserver.model.Location;
import net.sf.l2j.gameserver.model.zone.L2ZoneType;
import net.sf.l2j.gameserver.model.zone.type.L2ChaoticFreeZone;
import net.sf.l2j.gameserver.model.zone.type.L2ChaoticSelfZone;
import net.sf.l2j.gameserver.model.zone.type.L2PartyFarmZone;
import net.sf.l2j.gameserver.model.zone.type.L2PeaceZone;
import net.sf.l2j.gameserver.model.zone.type.L2TownZone;
import net.sf.l2j.gameserver.instancemanager.autofarm.AutofarmManager;
import net.sf.l2j.gameserver.instancemanager.autofarmsecondary.AutofarmSecondaryManager;
import net.sf.l2j.gameserver.model.actor.instance.L2PcInstance;
import net.sf.l2j.gameserver.model.item.instance.ItemInstance;
import net.sf.l2j.gameserver.model.item.kind.Item;
import net.sf.l2j.gameserver.model.zone.ZoneId;
import net.sf.l2j.gameserver.network.L2GameClient;
import net.sf.l2j.gameserver.network.serverpackets.ExShowScreenMessage;
import net.sf.l2j.gameserver.network.serverpackets.NpcHtmlMessage;
import net.sf.l2j.gameserver.skills.AbnormalEffect;

public final class OfflineFarm
{
    private static final Logger LOG = Logger.getLogger(OfflineFarm.class.getName());
    private static final String HTML_PATH = "data/html/mods/offlinefarm/";
    private static final Path REPORTS = Paths.get("data", "offlinefarm", "reports");
    private static final Path BALANCES = Paths.get("data", "offlinefarm", "balances");
    private static final ZoneId[] FORBIDDEN = { ZoneId.PEACE, ZoneId.FLAG_AREA, ZoneId.FLAG_AREA_SELF, ZoneId.PARTY_FARM };
    private static final OfflineFarm INSTANCE = new OfflineFarm();

    private final Map<Integer, Session> sessions = new ConcurrentHashMap<>();
    private final Map<String, Session> accounts = new ConcurrentHashMap<>();
    private final boolean enabled;
    private volatile boolean shuttingDown;
    private final int ticketId, minutes, minLevel, maxLevel, maxSessions, respawnRadius, maxZ, respawnSeconds;

    private OfflineFarm()
    {
        final Properties p = new Properties();
        final Path config = Paths.get("config", "custom", "OfflineFarm.properties");
        if (Files.isRegularFile(config))
        {
            try (java.io.InputStream input = Files.newInputStream(config))
            {
                p.load(input);
            }
            catch (IOException e)
            {
                LOG.log(Level.WARNING, "Could not load OfflineFarm.properties.", e);
                p.clear();
            }
        }
        ticketId = number(p, "TicketItemId", 0, 0, Integer.MAX_VALUE);
        minutes = number(p, "MinutesPerTicket", 60, 1, 1440);
        minLevel = number(p, "MinLevel", 20, 1, 100);
        maxLevel = number(p, "MaxLevel", 100, minLevel, 100);
        maxSessions = number(p, "MaxSessions", 100, 1, 1000);
        respawnRadius = number(p, "RespawnRadius", 250, 32, 3000);
        maxZ = number(p, "MaxZDifference", 300, 1, 1500);
        respawnSeconds = number(p, "RespawnSeconds", 300, 1, 3600);
        enabled = Boolean.parseBoolean(p.getProperty("Enabled", "false").trim()) && ticketId > 0;
        if (enabled)
            ThreadPoolManager.getInstance().scheduleGeneralAtFixedRate(this::tick, 1000, 1000);
    }

    public static OfflineFarm getInstance()
    {
        return INSTANCE;
    }

    private static int number(Properties p, String key, int fallback, int min, int max)
    {
        try
        {
            return Math.max(min, Math.min(max, Integer.parseInt(p.getProperty(key, String.valueOf(fallback)).trim())));
        }
        catch (NumberFormatException e)
        {
            return fallback;
        }
    }

    public boolean handle(L2PcInstance player, String command)
    {
        if ("offlinefarm status".equals(command))
            sendStatus(player);
        else if ("offlinefarm menu".equals(command))
            showMenu(player);
        else if ("offlinefarm start".equals(command))
            start(player);
        else if ("offlinefarm disconnect".equals(command))
        {
            closeClient(player);
        }
        else if ("offlinefarm stop".equals(command))
            stopOnline(player);
        else
            return false;
        return true;
    }

    private void sendStatus(L2PcInstance player)
    {
        synchronized (player)
        {
            final Session session = sessions.get(player.getObjectId());
            final boolean active = session != null && session.running;
            long remaining = active ? session.until - System.currentTimeMillis() : 0;
            if (!active)
            {
                try
                {
                    remaining = readBalance(player.getObjectId());
                }
                catch (IOException e)
                {
                    LOG.log(Level.WARNING, "Could not read Offline Farm balance.", e);
                }
            }
            player.sendPacket(new ExShowScreenMessage("CustomEvent=OfflineFarmV2|" + (active ? "1|" : "0|")
                + displaySeconds(remaining) + "|" + (player.isVip() ? "1" : "0"), 1));
        }
    }

    private void showMenu(L2PcInstance player)
    {
        synchronized (player)
        {
            sendStatus(player);
            final Session session = sessions.get(player.getObjectId());
            if (session != null && session.running)
            {
                sendHtml(player, "active.htm");
                return;
            }

            try
            {
                final long balance = readBalance(player.getObjectId());
                final String denied = rejection(player, balance);
                if (denied != null)
                    sendHtml(player, "blocked.htm", "%message%", escapeHtml(denied));
                else if (balance > 0)
                {
                    final long seconds = displaySeconds(balance);
                    sendHtml(player, "resume.htm", "%minutes%", Long.toString(seconds / 60),
                        "%seconds%", Long.toString(seconds % 60));
                }
                else
                    sendHtml(player, "start.htm", "%ticketId%", Integer.toString(ticketId),
                        "%minutes%", Integer.toString(minutes));
            }
            catch (IOException e)
            {
                LOG.log(Level.WARNING, "Could not read Offline Farm balance.", e);
                sendHtml(player, "blocked.htm", "%message%", "Saldo indisponivel. Tente novamente.");
            }
        }
    }

    private static long displaySeconds(long millis)
    {
        return (Math.max(0, millis) + 999) / 1000;
    }

    private String rejection(L2PcInstance player, long balance)
    {
        if (!enabled || shuttingDown || ItemTable.getInstance().getTemplate(ticketId) == null)
            return "Offline Farm indispon\u00edvel.";
        if (!validLocation(player))
            return "Offline Farm bloqueado em zonas de paz, flag e Party Farm.";
        if (player.getLevel() < minLevel || player.getLevel() > maxLevel || player.isAlikeDead()
            || player.isInCombat() || player.getPvpFlag() != 0 || player.isCastingNow() || player.isAttackingNow()
            || player.isInParty() || player.isInStoreMode() || player.isInOlympiadMode() || player.inObserverMode()
            || player.isInDuel() || player.isInArenaEvent() || player.isInFunEvent() || player.isFishing()
            || player.isLocked() || player.isMounted() || player.isPveModeActive() || player.isSitting()
            || player.isTeleporting() || player.getKarma() != 0 || player.getVehicle() != null
            || player.isCursedWeaponEquipped() || player.isFestivalParticipant() || player.isProcessingRequest()
            || player.getActiveTradeList() != null || player.getAppearance().getInvisible() || player.isInvul())
            return "Saia de combate, grupos e eventos para ativar.";
        if (player.isNoBuffProtected() && player.getAllEffects().length <= 8)
            return "A prote\u00e7\u00e3o de buffs do seu AutoFarm est\u00e1 ativa e faltam buffs.";
        if (AutofarmManager.INSTANCE.isAutofarming(player) || AutofarmSecondaryManager.INSTANCE.isAutofarming(player))
            return "Desative o AutoFarm online antes de iniciar.";
        if (balance == 0 && player.getInventory().getItemByItemId(ticketId) == null)
            return "Voc\u00ea precisa do ticket Offline Farm.";
        return null;
    }

    private static boolean validLocation(L2PcInstance player)
    {
        for (ZoneId zone : FORBIDDEN)
        {
            if (player.isInsideZone(zone))
                return false;
        }
        return true;
    }

    private static boolean validSpawnZone(int x, int y, int z)
    {
        for (L2ZoneType zone : ZoneManager.getInstance().getZones(x, y, z))
        {
            if (zone instanceof L2PeaceZone || zone instanceof L2ChaoticFreeZone
                || zone instanceof L2ChaoticSelfZone || zone instanceof L2PartyFarmZone
                || (zone instanceof L2TownZone && ((L2TownZone) zone).isPeaceZone()))
                return false;
        }
        return true;
    }

    private Location safeRespawn(Session session)
    {
        final GeoData geo = GeoData.getInstance();
        final PathFinding path = PathFinding.getInstance();
        if (!geo.hasGeo(session.deathX, session.deathY)
            || path instanceof net.sf.l2j.gameserver.geoengine.pathfinding.NullPathFinding)
            return null;

        final ThreadLocalRandom random = ThreadLocalRandom.current();
        final int clearance = Math.max(16, (int) Math.ceil(session.player.getBaseTemplate().getCollisionRadius()));
        for (int attempt = 0; attempt < 64; attempt++)
        {
            final int dx = random.nextInt(-respawnRadius, respawnRadius + 1);
            final int dy = random.nextInt(-respawnRadius, respawnRadius + 1);
            if ((long) dx * dx + (long) dy * dy > (long) respawnRadius * respawnRadius)
                continue;

            final int x = session.deathX + dx;
            final int y = session.deathY + dy;
            if (!geo.hasGeo(x, y))
                continue;
            final int z = geo.getHeight(x, y, session.deathZ);
            if (Math.abs(z - session.deathZ) > maxZ || !validSpawnZone(x, y, z + 5)
                || !reachesCell(geo, path, session.deathX, session.deathY, session.deathZ, x, y, z))
                continue;
            if (openNeighbor(geo, path, x, y, z, x + clearance, y)
                && openNeighbor(geo, path, x, y, z, x - clearance, y)
                && openNeighbor(geo, path, x, y, z, x, y + clearance)
                && openNeighbor(geo, path, x, y, z, x, y - clearance))
                return new Location(x, y, z);
        }
        return null;
    }

    private static boolean openNeighbor(GeoData geo, PathFinding path, int x, int y, int z, int tx, int ty)
    {
        if (!geo.hasGeo(tx, ty))
            return false;
        final int tz = geo.getHeight(tx, ty, z);
        return Math.abs(tz - z) <= 32 && reachesCell(geo, path, x, y, z, tx, ty, tz)
            && reachesCell(geo, path, tx, ty, tz, x, y, z);
    }

    private static boolean reachesCell(GeoData geo, PathFinding path, int x, int y, int z, int tx, int ty, int tz)
    {
        final Location reached = path.canMoveToTargetLoc(x, y, z, tx, ty, tz);
        return reached != null && geo.getGeoX(reached.getX()) == geo.getGeoX(tx)
            && geo.getGeoY(reached.getY()) == geo.getGeoY(ty) && Math.abs(reached.getZ() - tz) <= 8;
    }

    private void start(L2PcInstance player)
    {
        synchronized (player)
        {
            final long balance;
            try
            {
                balance = readBalance(player.getObjectId());
            }
            catch (IOException e)
            {
                LOG.log(Level.WARNING, "Could not read Offline Farm balance.", e);
                player.sendMessage("Nao foi possivel consultar o saldo do Offline Farm.");
                return;
            }
            final String denied = rejection(player, balance);
            if (denied != null)
            {
                player.sendMessage(denied);
                return;
            }
            final L2GameClient client = player.getClient();
            if (client == null || client.isDetached() || client.getActiveChar() != player
                || client.getState() != L2GameClient.GameClientState.IN_GAME)
                return;
            if (Files.isRegularFile(reportPath(player.getObjectId())))
            {
                player.sendMessage("Aguarde o relat\u00f3rio da sess\u00e3o anterior.");
                onEnterWorld(player);
                return;
            }
            final Session session = new Session(player, client);
            synchronized (sessions)
            {
                if (shuttingDown || sessions.size() >= maxSessions
                    || accounts.putIfAbsent(session.account, session) != null)
                {
                    player.sendMessage("Offline Farm sem vagas ou j\u00e1 ativo nesta conta.");
                    return;
                }
                sessions.put(player.getObjectId(), session);
            }
            boolean reportSaved = false;
            try
            {
                Files.createDirectories(REPORTS);
                AutofarmSecondaryManager.INSTANCE.startFarm(player);
                if (!AutofarmSecondaryManager.INSTANCE.isAutofarming(player))
                    return;
                if (balance == 0)
                {
                    if (!player.destroyItemByItemId("OfflineFarm", ticketId, 1, player, true))
                        return;
                    session.charged = true;
                }
                player.store();
                session.initialItems = inventory(player);
                saveReport(session, "Em andamento");
                reportSaved = true;
                if (balance > 0)
                    Files.delete(balancePath(player.getObjectId()));
                session.until = System.currentTimeMillis() + (balance > 0 ? balance : TimeUnit.MINUTES.toMillis(minutes));
                session.running = true;
                if ((player.getAbnormalEffect() & AbnormalEffect.SLEEP.getMask()) == 0)
                {
                    session.sleepVisual = true;
                    player.startAbnormalEffect(AbnormalEffect.SLEEP);
                }
                showMenu(player);
            }
            catch (IOException | RuntimeException e)
            {
                LOG.log(Level.WARNING, "Could not start Offline Farm.", e);
                player.sendMessage("N\u00e3o foi poss\u00edvel iniciar o Offline Farm.");
            }
            finally
            {
                if (!session.running)
                {
                    remove(session);
                    try
                    {
                        AutofarmSecondaryManager.INSTANCE.stopFarm(player);
                    }
                    finally
                    {
                        if (session.charged)
                            player.addItem("OfflineFarmRefund", ticketId, 1, player, true);
                    }
                    if (reportSaved)
                    {
                        try { Files.deleteIfExists(reportPath(player.getObjectId())); }
                        catch (IOException e) { LOG.log(Level.WARNING, "Could not remove aborted Offline Farm report.", e); }
                    }
                }
            }
        }
    }

    public boolean disconnect(L2PcInstance player)
    {
        return detachSession(player, player.getClient(), false);
    }

    public boolean onConnectionLost(L2PcInstance player, L2GameClient client)
    {
        return detachSession(player, client, true);
    }

    /**
     * Consumes the logout request when the player has an armed session.
     * A rejected transition must not fall through to regular character deletion.
     */
    public boolean handleLogout(L2PcInstance player)
    {
        synchronized (player)
        {
            final Session session = sessions.get(player.getObjectId());
            if (session == null || !session.running || session.detached)
                return false;

            detachSession(player, player.getClient(), false);
            return true;
        }
    }

    private boolean detachSession(L2PcInstance player, L2GameClient client, boolean connectionAlreadyClosed)
    {
        synchronized (player)
        {
            final Session session = sessions.get(player.getObjectId());
            if (session == null || !session.running || session.detached)
                return false;

            final String failure = detachFailure(session, client);
            if (failure != null)
                return reportDetachFailure(player, connectionAlreadyClosed, failure);

            if (!client.detachForOfflineFarm(player, connectionAlreadyClosed))
                return reportDetachFailure(player, connectionAlreadyClosed,
                    "Conexao ja desligada ou com limpeza de logout agendada.");

            session.detached = true;
            if (player.isTeleporting())
                player.onTeleported();
            if (!player.isAlikeDead())
            {
                player.abortCast();
                player.abortAttack();
                player.stopMove(null);
                player.setTarget(null);
                player.getAI().setIntention(CtrlIntention.ACTIVE);
            }
            if (!player.isAlikeDead() && validLocation(player)
                && !AutofarmSecondaryManager.INSTANCE.isAutofarming(player))
                AutofarmSecondaryManager.INSTANCE.startFarm(player);
            LOG.info("Offline Farm: detached character " + player.getObjectId()
                + ", routine active=" + AutofarmSecondaryManager.INSTANCE.isAutofarming(player));
            return true;
        }
    }

    private String detachFailure(Session session, L2GameClient client)
    {
        final L2PcInstance player = session.player;
        if (client == null || client != session.client || player.getClient() != client || !player.isOnline())
            return "Sessao sem conexao vinculada ao personagem.";
        if (System.currentTimeMillis() >= session.until)
            return "Tempo da sessao esgotado.";
        if (!validLocation(player) || player.isInsideZone(ZoneId.NO_RESTART))
            return "A zona atual nao permite a transicao para o modo offline.";
        if (player.isInParty() || player.isInStoreMode())
            return "Saia da party ou feche a loja.";
        if (player.isInOlympiadMode() || player.isInArenaEvent() || player.isInFunEvent())
            return "Saia do evento antes de desconectar.";
        if (player.isLocked() || player.getActiveEnchantItem() != null || player.getActiveTradeList() != null)
            return "Finalize a acao, o enchant ou a troca em andamento.";
        return null;
    }

    private boolean reportDetachFailure(L2PcInstance player, boolean connectionAlreadyClosed, String failure)
    {
        LOG.info("Offline Farm: detach refused for " + player.getObjectId() + ": " + failure);
        if (!connectionAlreadyClosed)
        {
            player.sendMessage("Offline Farm: " + failure);
            player.sendPacket(net.sf.l2j.gameserver.network.serverpackets.ActionFailed.STATIC_PACKET);
        }
        return false;
    }

    private void closeClient(L2PcInstance player)
    {
        synchronized (player)
        {
            final Session session = sessions.get(player.getObjectId());
            if (session == null || !session.running || session.detached)
            {
                player.sendMessage("Offline Farm: nenhuma sessao ativa.");
                return;
            }
            final String failure = detachFailure(session, player.getClient());
            if (failure != null)
            {
                reportDetachFailure(player, false, failure);
                return;
            }
            // RequestExit closes the client. The existing logout/disconnect hook detaches the session.
            player.sendPacket(new ExShowScreenMessage("CustomEvent=OfflineFarmCloseGame", 1));
        }
    }

    private void stopOnline(L2PcInstance player)
    {
        synchronized (player)
        {
            final Session session = sessions.get(player.getObjectId());
            if (session == null || !session.running || session.detached || player.getClient() != session.client)
                return;

            final long remaining = Math.max(0, session.until - System.currentTimeMillis());
            if (remaining > 0)
            {
                try
                {
                    saveBalance(player.getObjectId(), remaining);
                }
                catch (IOException e)
                {
                    LOG.log(Level.WARNING, "Could not save Offline Farm balance.", e);
                    player.sendMessage("Nao foi possivel salvar o tempo. A sessao continua ativa.");
                    return;
                }
            }
            finish(session, "Sessao encerrada", false);
        }
    }

    public L2PcInstance reconnect(L2PcInstance player, String account)
    {
        synchronized (player)
        {
            final Session session = sessions.get(player.getObjectId());
            if (session == null || !session.running || !session.detached || !session.account.equals(account))
                return null;
            finish(session, "Reconex\u00e3o", true);
            return player;
        }
    }

    public boolean isDetachedSession(L2PcInstance player)
    {
        final Session session = sessions.get(player.getObjectId());
        return session != null && session.player == player && session.running && session.detached
            && System.currentTimeMillis() < session.until;
    }

    public void recordKill(L2PcInstance player)
    {
        final Session session = sessions.get(player.getObjectId());
        if (session != null && session.running)
            session.kills.incrementAndGet();
    }

    private void tick()
    {
        for (Session session : sessions.values())
        {
            final L2PcInstance player = session.player;
            synchronized (player)
            {
                if (!session.running || sessions.get(player.getObjectId()) != session)
                    continue;
                try
                {
                    final long now = System.currentTimeMillis();
                    if (now >= session.until || !player.isOnline() || !validLocation(player))
                    {
                        final String reason = now >= session.until ? "Tempo esgotado"
                            : !player.isOnline() ? "Personagem removido do mundo" : "Zona bloqueada";
                        finish(session, reason, false);
                        continue;
                    }
                    if (player.isAlikeDead())
                    {
                        if (session.reviveAt == 0)
                        {
                            session.deaths++;
                            session.deathX = player.getX();
                            session.deathY = player.getY();
                            session.deathZ = player.getZ();
                            session.reviveAt = now + TimeUnit.SECONDS.toMillis(respawnSeconds);
                            AutofarmSecondaryManager.INSTANCE.stopFarm(player);
                        }
                        if (now >= session.reviveAt)
                        {
                            final Location spawn = safeRespawn(session);
                            if (spawn == null)
                            {
                                finish(session, "Sem ponto seguro para renascer", false);
                                continue;
                            }
                            player.doRevive();
                            player.teleToLocation(spawn, 0);
                            session.reviveAt = 0;
                        }
                    }
                    else if (!AutofarmSecondaryManager.INSTANCE.isAutofarming(player) && !player.isTeleporting())
                    {
                        if (player.isNoBuffProtected() && player.getAllEffects().length <= 8)
                        {
                            finish(session, "Prote\u00e7\u00e3o de buffs", false);
                            continue;
                        }
                        AutofarmSecondaryManager.INSTANCE.startFarm(player);
                    }
                    if (!session.detached && now >= session.nextStatus)
                    {
                        session.nextStatus = now + 5000;
                        sendStatus(player);
                    }
                    if (now >= session.checkpoint)
                    {
                        session.checkpoint = now + 15000;
                        player.store();
                        saveReport(session, "Em andamento");
                    }
                }
                catch (IOException | RuntimeException e)
                {
                    LOG.log(Level.WARNING, "Offline Farm session failed for " + player.getObjectId(), e);
                    finish(session, "Sess\u00e3o interrompida", false);
                }
            }
        }
    }

    public void shutdown()
    {
        synchronized (sessions)
        {
            shuttingDown = true;
        }
        for (Session session : sessions.values())
        {
            synchronized (session.player)
            {
                if (session.running)
                    finish(session, "Rein\u00edcio do servidor", false);
            }
        }
    }

    private void finish(Session session, String reason, boolean reconnect)
    {
        session.running = false;
        final L2PcInstance player = session.player;
        if (session.detached)
            LOG.info("Offline Farm: finished character " + player.getObjectId() + ": " + reason);
        try
        {
            if (session.sleepVisual)
                player.stopAbnormalEffect(AbnormalEffect.SLEEP);
            AutofarmSecondaryManager.INSTANCE.stopFarm(player);
            player.store();
            saveReport(session, reason);
        }
        catch (IOException | RuntimeException e)
        {
            LOG.log(Level.WARNING, "Could not finalize Offline Farm report.", e);
        }
        finally
        {
            remove(session);
            if (session.detached)
            {
                session.client.setActiveChar(null);
                player.setClient(null);
                if (!reconnect && player.isOnline())
                    player.deleteMe();
            }
            else if (player.isOnline() && player.getClient() == session.client && !session.client.isDetached())
            {
                sendStatus(player);
                onEnterWorld(player);
            }
        }
    }

    private void remove(Session session)
    {
        sessions.remove(session.player.getObjectId(), session);
        accounts.remove(session.account, session);
    }

    private static Map<Integer, Long> inventory(L2PcInstance player)
    {
        final Map<Integer, Long> counts = new HashMap<>();
        for (ItemInstance item : player.getInventory().getItems())
        {
            if (item != null)
                counts.merge(item.getItemId(), (long) item.getCount(), Long::sum);
        }
        return counts;
    }

    private static Path balancePath(int objectId)
    {
        return BALANCES.resolve(objectId + ".txt");
    }

    private static long readBalance(int objectId) throws IOException
    {
        try
        {
            final long balance = Long.parseLong(new String(Files.readAllBytes(balancePath(objectId)),
                java.nio.charset.StandardCharsets.US_ASCII).trim());
            if (balance <= 0 || balance > TimeUnit.DAYS.toMillis(1))
                throw new IOException("Invalid Offline Farm balance for character " + objectId);
            return balance;
        }
        catch (java.nio.file.NoSuchFileException e)
        {
            return 0;
        }
        catch (NumberFormatException e)
        {
            throw new IOException("Invalid Offline Farm balance for character " + objectId, e);
        }
    }

    private static void saveBalance(int objectId, long millis) throws IOException
    {
        Files.createDirectories(BALANCES);
        final Path temp = Files.createTempFile(BALANCES, objectId + "-", ".tmp");
        try
        {
            Files.write(temp, Long.toString(millis).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            Files.move(temp, balancePath(objectId), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        }
        finally
        {
            Files.deleteIfExists(temp);
        }
    }

    private static Path reportPath(int objectId)
    {
        return REPORTS.resolve(objectId + ".properties");
    }

    private static void saveReport(Session session, String reason) throws IOException
    {
        final L2PcInstance player = session.player;
        final Properties p = new Properties();
        p.setProperty("reason", reason);
        p.setProperty("seconds", Long.toString(Math.max(0, Math.min(System.currentTimeMillis(), session.until) - session.start) / 1000));
        p.setProperty("xp", Long.toString(Math.max(0, player.getExp() - session.xp)));
        p.setProperty("sp", Long.toString(Math.max(0, (long) player.getSp() - session.sp)));
        p.setProperty("deaths", Integer.toString(session.deaths));
        p.setProperty("kills", Integer.toString(session.kills.get()));
        for (Map.Entry<Integer, Long> entry : inventory(player).entrySet())
        {
            final long gain = entry.getValue() - session.initialItems.getOrDefault(entry.getKey(), 0L);
            if (gain > 0)
                p.setProperty("item." + entry.getKey(), Long.toString(gain));
        }
        final Path report = reportPath(player.getObjectId());
        final Path temp = Files.createTempFile(REPORTS, player.getObjectId() + "-", ".tmp");
        try
        {
            try (java.io.OutputStream output = Files.newOutputStream(temp))
            {
                p.store(output, "Offline Farm");
            }
            try { Files.move(temp, report, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
            catch (AtomicMoveNotSupportedException e) { Files.move(temp, report, StandardCopyOption.REPLACE_EXISTING); }
        }
        finally
        {
            Files.deleteIfExists(temp);
        }
    }

    public void onEnterWorld(L2PcInstance player)
    {
        final L2GameClient client = player.getClient();
        final Path path = reportPath(player.getObjectId());
        if (client == null || !Files.isRegularFile(path))
            return;
        ThreadPoolManager.getInstance().scheduleGeneral(() ->
        {
            synchronized (player)
            {
                if (!player.isOnline() || player.getClient() != client || client.isDetached())
                    return;
                try
                {
                    final Properties p = new Properties();
                    try (java.io.InputStream input = Files.newInputStream(path)) { p.load(input); }
                    final String reason = p.getProperty("reason", "");
                    final StringBuilder items = new StringBuilder();
                    final Map<Integer, String> loot = new TreeMap<>();
                    for (String key : p.stringPropertyNames())
                    {
                        if (key.startsWith("item."))
                            loot.put(Integer.parseInt(key.substring(5)), p.getProperty(key));
                    }
                    final String report = loadHtml(player, "report.htm");
                    if (report == null)
                        return;
                    final String content = report
                        .replace("%reason%", escapeHtml("Em andamento".equals(reason) ? "Sess\u00e3o interrompida" : reason))
                        .replace("%seconds%", escapeHtml(p.getProperty("seconds", "0")))
                        .replace("%xp%", escapeHtml(p.getProperty("xp", "0")))
                        .replace("%sp%", escapeHtml(p.getProperty("sp", "0")))
                        .replace("%kills%", escapeHtml(p.getProperty("kills", "0")))
                        .replace("%deaths%", escapeHtml(p.getProperty("deaths", "0")));
                    if (loot.isEmpty())
                    {
                        final String empty = loadHtml(player, "report-empty.htm");
                        if (empty == null)
                            return;
                        items.append(empty);
                    }
                    else
                    {
                        final String row = loadHtml(player, "report-item.htm");
                        final String more = loadHtml(player, "report-more.htm");
                        if (row == null || more == null)
                            return;

                        final int itemSlots = (content.length() - content.replace("%items%", "").length()) / "%items%".length();
                        final int maxItemsLength = itemSlots == 0 ? 0
                            : (8192 - content.length()) / itemSlots + "%items%".length();
                        int displayed = 0;
                        for (Map.Entry<Integer, String> item : loot.entrySet())
                        {
                            final Item template = ItemTable.getInstance().getTemplate(item.getKey());
                            final String name = template == null ? "Item " + item.getKey() : template.getName();
                            final String icon = template == null ? null : template.getIcon();
                            final String itemHtml = row.replace("%itemIcon%", icon == null || icon.trim().isEmpty()
                                ? "icon.etc_question_mark_i00" : escapeHtml(icon).replace("\"", "&quot;"))
                                .replace("%itemName%", escapeHtml(name))
                                .replace("%itemCount%", escapeHtml(item.getValue()));
                            final boolean lastItem = displayed + 1 == loot.size();
                            if (displayed >= 40 || items.length() + itemHtml.length() + (lastItem ? 0 : more.length()) > maxItemsLength)
                            {
                                items.append(more);
                                break;
                            }
                            items.append(itemHtml);
                            displayed++;
                        }
                    }
                    final String rendered = content.replace("%items%", items.toString());
                    if (rendered.length() <= 8192)
                    {
                        sendRenderedHtml(player, rendered);
                        Files.deleteIfExists(path);
                    }
                    else
                    {
                        LOG.warning("Offline Farm report HTML exceeds the NPC HTML limit.");
                    }
                }
                catch (IOException | RuntimeException e)
                {
                    LOG.log(Level.WARNING, "Could not show Offline Farm report.", e);
                }
            }
        }, 1500);
    }

    private static String escapeHtml(String value)
    {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static String loadHtml(L2PcInstance player, String file)
    {
        final String path = HTML_PATH + file;
        final String html = HtmCache.getInstance().getHtm(path);
        if (html == null)
        {
            LOG.warning("Missing Offline Farm HTML: " + path);
            player.sendMessage("Offline Farm: arquivo ausente " + path);
        }
        return html;
    }

    private static void sendHtml(L2PcInstance player, String file, String... replacements)
    {
        String content = loadHtml(player, file);
        if (content == null)
            return;
        for (int i = 0; i < replacements.length; i += 2)
            content = content.replace(replacements[i], replacements[i + 1]);

        sendRenderedHtml(player, content);
    }

    private static void sendRenderedHtml(L2PcInstance player, String content)
    {
        final NpcHtmlMessage html = new NpcHtmlMessage(0);
        html.setHtml(content);
        player.sendPacket(html);
    }

    private static final class Session
    {
        final L2PcInstance player;
        final L2GameClient client;
        final String account;
        final long start = System.currentTimeMillis();
        final long xp;
        long until;
        final int sp;
        Map<Integer, Long> initialItems;
        long checkpoint = start + 15000, reviveAt, nextStatus = start + 5000;
        int deaths, deathX, deathY, deathZ;
        final java.util.concurrent.atomic.AtomicInteger kills = new java.util.concurrent.atomic.AtomicInteger();
        boolean charged, sleepVisual;
        volatile boolean detached;
        volatile boolean running;

        Session(L2PcInstance player, L2GameClient client)
        {
            this.player = player;
            this.client = client;
            account = client.getAccountName();
            xp = player.getExp();
            sp = player.getSp();
        }
    }
}
