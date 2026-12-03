package com.avalon.game.bot;

import com.avalon.game.common.BusinessException;
import com.avalon.game.game.*;
import com.avalon.game.game.AvalonRepository.*;
import com.avalon.game.game.GameTypes.*;
import com.avalon.game.me.MeService;
import com.avalon.game.realtime.RoomEventPublisher;
import com.avalon.game.room.RoomService;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** Real JDBC + Spring transactions, isolated in-memory DB; never connects to production. */
class BotGameIntegrationTest {
    AnnotationConfigApplicationContext context;
    AvalonRepository repository;
    RoomService rooms;
    GameService games;
    BotTurnService bots;
    JdbcTemplate jdbc;
    long host;
    long outsider;
    @BeforeEach void setup() throws Exception {
        context = new AnnotationConfigApplicationContext(Config.class);
        jdbc = context.getBean(JdbcTemplate.class);
        repository = context.getBean(AvalonRepository.class);
        rooms = context.getBean(RoomService.class);
        games = context.getBean(GameService.class);
        bots = context.getBean(BotTurnService.class);
        // Only adapt MySQL-specific syntax for H2. The tracked schema itself is not changed.
        String sql = Files.readString(Path.of("../docs/sql/001_avalon_init.sql"))
                .replaceAll("ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci", "")
                .replace("TINYINT(1)", "TINYINT").replace(" JSON ", " VARCHAR(2048) ");
        var alter = java.util.regex.Pattern.compile("(?s)ALTER TABLE t_avalon_game\\s+(.*?);").matcher(sql);
        if (alter.find()) {
            String replacement = Arrays.stream(alter.group(1).split(",\\s*ADD "))
                    .map(clause -> "ALTER TABLE t_avalon_game " + (clause.startsWith("ADD ") ? clause : "ADD " + clause) + ";")
                    .collect(java.util.stream.Collectors.joining("\n"));
            sql = alter.replaceFirst(java.util.regex.Matcher.quoteReplacement(replacement));
        }
        try (var connection = context.getBean(DataSource.class).getConnection()) {
            ScriptUtils.executeSqlScript(connection, new ByteArrayResource(sql.getBytes(StandardCharsets.UTF_8)));
        }
        host = repository.insertUser("WECHAT", "host", "真人房主");
        outsider = repository.insertUser("WECHAT", "outsider", "房外用户");
    }
    @AfterEach void close() {
        if (jdbc != null) jdbc.execute("shutdown");
        if (context != null) context.close();
    }
    long lobby(int count) {
        long id = rooms.create(host, count, null).roomId();
        for (int n = 1; n < count; n++) rooms.addBot(host, id);
        return id;
    }
    @ParameterizedTest @ValueSource(ints = {7,10})
    void actualBotGameRevealsOberonToEveryViewerThroughAuthenticatedApi(int count) throws Exception {
        // Real shuffled dealing, JDBC and transactions: do not manufacture an ASSASSINATION state.
        long id = lobby(count);
        var properties = new com.avalon.game.auth.JwtProperties();
        properties.setSecret("isolated-integration-test-signing-key-not-a-production-secret");
        var jwt = new com.avalon.game.auth.JwtService(properties);
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(
                new GameController(games), new com.avalon.game.room.RoomController(rooms),
                new GameHistoryController(context.getBean(GameHistoryService.class)))
                .setControllerAdvice(new com.avalon.game.common.GlobalExceptionHandler())
                .addInterceptors(new com.avalon.game.auth.AuthInterceptor(jwt)).build();
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/avalon/game/start")
                .param("roomId", Long.toString(id)).header("Authorization", "Bearer " + jwt.create(host)))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk());
        var players = repository.players(id);
        assertEquals(GameRuleConfig.forPlayers(count).roles().stream().sorted().toList(),
                players.stream().map(GamePlayerRow::role).sorted().toList());
        var assassin = players.stream().filter(p -> p.role() == Role.ASSASSIN).findFirst().orElseThrow();
        var oberon = players.stream().filter(p -> p.role() == Role.OBERON).findFirst().orElseThrow();
        var morgana = players.stream().filter(p -> p.role() == Role.MORGANA).findFirst().orElseThrow();
        games.confirmRole(host, id);
        for (int tick = 1; tick < count; tick++) bots.act(id);
        assertEquals(Phase.TEAM_BUILDING, repository.game(id, false).orElseThrow().phase());
        assertEquals(List.of(), games.myRole(oberon.userId(), id).visiblePlayers());
        assertFalse(games.myRole(assassin.userId(), id).visiblePlayers().stream().anyMatch(p -> p.playerId() == oberon.id()));
        assertTrue(games.myRole(assassin.userId(), id).visiblePlayers().stream().anyMatch(p -> p.playerId() == morgana.id()));
        assertTrue(games.state(host, id).revealedEvilIdentities().isEmpty());
        var json = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
        var diagnostics = new LinkedHashMap<String,Object>();
        diagnostics.put("playerCount", count);
        diagnostics.put("players", players.stream().map(p -> Map.of("seatNo",p.seatNo(),"playerId",p.id(),
                "nickname",p.nickname(),"roleCode",p.role().name(),"alignment",p.alignment().name())).toList());
        diagnostics.put("normal", players.stream().map(p -> Map.of("room",rooms.get(p.userId(),id),
                "game",games.state(p.userId(),id),"role",games.myRole(p.userId(),id),
                "timeline",context.getBean(GameHistoryService.class).timeline(p.userId(),id))).toList());
        // Complete a real task before the early strike, so live history/cards are also exercised.
        var leader = repository.gamePlayerById(repository.game(id,false).orElseThrow().leaderGamePlayerId()).orElseThrow();
        var team = players.stream().limit(GameRuleConfig.forPlayers(count).teamSize(1)).toList();
        games.submitTeam(leader.userId(),id,team.stream().map(GamePlayerRow::id).toList());
        for (var p : players) games.vote(p.userId(),id,VoteChoice.REJECT);
        leader = repository.gamePlayerById(repository.game(id,false).orElseThrow().leaderGamePlayerId()).orElseThrow();
        games.submitTeam(leader.userId(),id,team.stream().map(GamePlayerRow::id).toList());
        for (var p : players) games.vote(p.userId(),id,VoteChoice.APPROVE);
        for (var p : team) games.mission(p.userId(),id,MissionChoice.SUCCESS);
        var start = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(
                "/api/avalon/game/"+id+"/assassination/start").header("Authorization","Bearer "+jwt.create(assassin.userId())))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        var expected = count == 7 ? Set.of("MORGANA","ASSASSIN","OBERON") : Set.of("MORGANA","ASSASSIN","MORDRED","OBERON");
        var publicList = json.readTree(start).path("data").path("revealedEvilIdentities");
        var codes = new HashSet<String>(); publicList.forEach(p -> codes.add(p.path("roleCode").asText()));
        assertEquals(expected,codes); assertEquals(expected.size(),publicList.size());
        var target = players.stream().filter(p -> p.alignment() == Alignment.GOOD).findFirst().orElseThrow();
        for (boolean selected : List.of(false,true)) {
            if (selected) mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(
                    "/api/avalon/game/"+id+"/assassination/target").header("Authorization","Bearer "+jwt.create(assassin.userId()))
                    .contentType("application/json").content("{\"targetPlayerId\":"+target.id()+"}"))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk());
            var snapshots = new ArrayList<Map<String,Object>>();
            for (var viewer : players) {
                var stateJson = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/avalon/game/"+id)
                        .header("Authorization","Bearer "+jwt.create(viewer.userId())))
                        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                        .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
                var state = json.readTree(stateJson).path("data");
                assertEquals(publicList,state.path("revealedEvilIdentities"));
                assertTrue(state.path("identities").isEmpty(),"GOOD identities remain secret");
                assertEquals(games.state(viewer.userId(),id).revealedEvilIdentities(),games.state(host,id).revealedEvilIdentities());
                var room = rooms.get(viewer.userId(),id);
                for (var reveal : publicList) assertTrue(room.players().stream().anyMatch(p -> p.playerId() == reveal.path("playerId").asLong()));
                var roomJson = json.valueToTree(room).path("players");
                for (var p : roomJson) for (String secret : List.of("roleCode","alignment","knowledgeType")) assertFalse(p.has(secret));
                if (selected) assertEquals(Set.of("playerId","seatNo","nickname"),
                        json.convertValue(state.path("assassinationTarget"),Map.class).keySet());
                snapshots.add(Map.of("room",room,"game",state,"role",games.myRole(viewer.userId(),id),
                        "timeline",context.getBean(GameHistoryService.class).timeline(viewer.userId(),id)));
            }
            diagnostics.put(selected ? "selected" : "waiting",snapshots);
        }
        // Local diagnostic artifact used by native WeChat QA; never committed, no real accounts or JWTs.
        Path output = Path.of("target/assassination-"+count+"-diagnostic.json");
        Files.createDirectories(output.getParent());
        Files.writeString(output,json.writerWithDefaultPrettyPrinter().writeValueAsString(diagnostics));
        System.out.println("ASSASSINATION_DIAGNOSTIC "+count+" players="+json.writeValueAsString(diagnostics.get("players"))
                +" public="+publicList+" assassinPrivate="+json.writeValueAsString(games.myRole(assassin.userId(),id).visiblePlayers())
                +" oberonPrivate=[] artifact="+output);
        games.end(host,id);
        assertTrue(repository.game(id,false).isEmpty());
        assertEquals(0,jdbc.queryForObject("select count(*) from t_avalon_user where provider='BOT'",Integer.class));
    }
    @Test void hostCanAddAndRemoveBotsAndSeatsFillTheSmallestGap() throws Exception {
        long id = rooms.create(host, 5, null).roomId();
        var first = rooms.addBot(host, id).players().stream().filter(RoomService.PlayerView::isBot).findFirst().orElseThrow();
        rooms.seat(host, id, 5);
        var view = rooms.addBot(host, id);
        assertEquals(1, view.players().stream().filter(p -> p.isBot() && p.playerId() != first.playerId()).findFirst().orElseThrow().seatNo());
        long botUser = repository.gamePlayer(id, first.playerId()).orElseThrow().userId();
        rooms.removeBot(host, id, first.playerId());
        assertTrue(repository.user(botUser).isEmpty());
        assertEquals(2, rooms.get(host, id).currentPlayers());
        String json = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(view);
        assertTrue(json.contains("\"isBot\":true"));
        assertTrue(json.contains("\"testGame\":true"));
        assertFalse(json.contains("roleCode")); assertFalse(json.contains("alignment"));
    }
    @Test void onlyHostMayManageBotsAndHumansCannotBeRemovedAsBots() {
        long id = rooms.create(host, 5, null).roomId();
        var human = rooms.join(outsider, rooms.get(host,id).roomCode(), null);
        assertEquals("FORBIDDEN", assertThrows(BusinessException.class, () -> rooms.addBot(outsider,id)).getCode());
        assertThrows(BusinessException.class, () -> rooms.removeBot(host,id,human.myPlayerId()));
        assertThrows(BusinessException.class, () -> rooms.removeBot(outsider,id,human.myPlayerId()));
        assertEquals(2, rooms.get(host,id).currentPlayers());
    }
    @Test void fullRoomAndStartedGameRejectBotManagement() {
        long id = lobby(5);
        assertThrows(BusinessException.class, () -> rooms.addBot(host,id));
        long bot = rooms.get(host,id).players().stream().filter(RoomService.PlayerView::isBot).findFirst().orElseThrow().playerId();
        games.start(host,id);
        assertThrows(BusinessException.class, () -> rooms.addBot(host,id));
        assertThrows(BusinessException.class, () -> rooms.removeBot(host,id,bot));
    }
    @ParameterizedTest @ValueSource(ints = {5,6,7,8,9,10})
    void humanAndBotsCanCompleteEverySupportedGameSize(int count) {
        long id = lobby(count);
        games.start(host,id);
        playToFinish(id);
        GameRow finished = repository.game(id,false).orElseThrow();
        assertEquals("FINISHED", finished.status());
        assertNotNull(finished.winner());
        assertTrue(repository.players(id).stream().allMatch(GamePlayerRow::confirmed));
        assertEquals(0, context.getBean(MeService.class).stats(host).totalGames());
        assertEquals(0, context.getBean(MeService.class).games(host,1,10,null).total());
        assertThrows(BusinessException.class, () -> context.getBean(GameHistoryService.class).replay(host,id));
        assertTrue(jdbc.queryForObject("select count(*) from t_avalon_proposal where game_id=?", Integer.class,id) > 0);
        // Rematch retains identities as account records and seats, not previous game records.
        Set<Long> botUsers = repository.botUserIds(id);
        var next = games.restart(host,id);
        assertEquals("WAITING", next.status()); assertNull(next.currentGameId());
        assertTrue(repository.game(id,false).isEmpty());
        assertEquals(botUsers,repository.botUserIds(next.roomId()));
        assertTrue(repository.players(next.roomId()).stream().allMatch(p -> p.role()==null && !p.confirmed()));
        assertEquals(0,jdbc.queryForObject("select count(*) from t_avalon_vote",Integer.class));
        assertEquals(0,jdbc.queryForObject("select count(*) from t_avalon_mission_action",Integer.class));
    }
    @Test void botConfirmationRequiresManualStartAndThePreviousSettlementSurvivesTwoGames() {
        long first = lobby(5);
        games.dealRoles(host, first);
        for (int i = 0; i < 4; i++) bots.act(first);
        assertEquals(4, games.state(host, first).confirmedCount());
        games.confirmRole(host, first);
        assertEquals("ROLE_CONFIRM", games.state(host, first).phase());
        bots.act(first);
        assertEquals("ROLE_CONFIRM", games.state(host, first).phase());
        games.startConfirmedGame(host, first);
        playToFinish(first);
        var botUsers = repository.botUserIds(first);
        var next = games.returnToLobby(host, first);
        long second = next.roomId();
        assertEquals("FINISHED", games.state(host, first).phase());
        assertEquals(botUsers, repository.botUserIds(second));
        games.dealRoles(host, second);
        for (int i = 0; i < 4; i++) bots.act(second);
        games.confirmRole(host, second);
        assertEquals("ROLE_CONFIRM", games.state(host, second).phase());
        games.startConfirmedGame(host, second);
        playToFinish(second);
        assertEquals("FINISHED", games.state(host, second).phase());
        assertEquals(0, context.getBean(MeService.class).stats(host).totalGames());
    }

    void playToFinish(long id) {
        BotStrategy humanStrategy = new BotStrategy(new Random(301));
        for (int tick = 0; tick < 1000; tick++) {
            GameRow game = repository.game(id,false).orElseThrow();
            if (game.phase() == Phase.FINISHED) return;
            GamePlayerRow me = repository.player(id,host).orElseThrow();
            List<GamePlayerRow> players = repository.players(id);
            switch (game.phase()) {
                case ROLE_CONFIRM -> { if (!me.confirmed()) games.confirmRole(host,id); }
                case TEAM_BUILDING -> {
                    if (game.leaderGamePlayerId()==me.id()) games.submitTeam(host,id,humanStrategy.team(me.id(),
                            players.stream().map(GamePlayerRow::id).toList(),GameRuleConfig.forPlayers(players.size()).teamSize(game.missionNo())));
                }
                case TEAM_VOTING -> {
                    var proposal=repository.currentProposal(id,game.missionNo(),game.proposalNo()).orElseThrow();
                    if (!repository.hasVote(proposal.id(),me.id())) games.vote(host,id,VoteChoice.APPROVE);
                }
                case MISSION_EXECUTING -> {
                    var proposal=repository.currentProposal(id,game.missionNo(),game.proposalNo()).orElseThrow();
                    var mission=repository.currentMission(id,game.missionNo()).orElseThrow();
                    if (proposal.teamPlayerIds().contains(me.id()) && !repository.hasAction(mission.id(),me.id())) games.mission(host,id,MissionChoice.SUCCESS);
                }
                case LADY_OF_LAKE -> {
                    if (game.ladyHolderGamePlayerId()==me.id()) games.inspectWithLady(host,id,players.stream()
                            .filter(p -> p.id()!=me.id() && !repository.ladyHolderHistory(id).contains(p.id())).findFirst().orElseThrow().id());
                }
                case ASSASSINATION -> {
                    if (me.role()==Role.ASSASSIN) games.assassinate(host,id,players.stream().filter(p -> p.alignment()==Alignment.GOOD).findFirst().orElseThrow().id());
                }
                default -> fail("Unexpected phase " + game.phase());
            }
            bots.act(id);
        }
        fail("Game stalled");
    }
    @Test void soleRealHostMustCloseWaitingBotRoomAndCleanupPreservesRealAccounts() {
        long id = lobby(5);
        assertFalse(rooms.get(host, id).canLeaveLobby());
        assertEquals("HOST_MUST_STAY", assertThrows(BusinessException.class, () -> rooms.leave(host,id)).getCode());
        assertEquals("HOST_MUST_STAY", assertThrows(BusinessException.class, () -> rooms.stand(host,id)).getCode());
        games.end(host,id);
        assertTrue(repository.game(id,false).isEmpty());
        assertEquals(0,jdbc.queryForObject("select count(*) from t_avalon_user where provider='BOT'",Integer.class));
        assertTrue(repository.user(host).isPresent()); assertTrue(repository.user(outsider).isPresent());
    }
    @Test void botCannotBecomeOwnerWhenHostLeaves() {
        long id=rooms.create(host,5,null).roomId();
        rooms.addBot(host,id);
        rooms.join(outsider,rooms.get(host,id).roomCode(),null);
        rooms.leave(host,id);
        assertEquals(outsider,repository.game(id,false).orElseThrow().ownerUserId());
    }
    @Test void hostEndingRunningBotGameDeletesAllTransientDataAndStopsTicks() {
        long id=lobby(5);
        games.start(host,id);
        for (int i=0;i<4;i++) {
            if (!repository.player(id,host).orElseThrow().confirmed()) games.confirmRole(host,id);
            bots.act(id);
        }
        var players=repository.players(id);
        var leader=repository.gamePlayerById(repository.game(id,false).orElseThrow().leaderGamePlayerId()).orElseThrow();
        games.submitTeam(leader.userId(),id,List.of(players.get(0).id(),players.get(1).id()));
        games.vote(host,id,VoteChoice.APPROVE);
        bots.act(id);
        assertThrows(BusinessException.class,()->games.end(outsider,id));
        games.end(host,id);
        assertTrue(repository.game(id,false).isEmpty());
        assertEquals(0,jdbc.queryForObject("select count(*) from t_avalon_vote",Integer.class));
        assertEquals(0,jdbc.queryForObject("select count(*) from t_avalon_proposal",Integer.class));
        bots.act(id); // Stale tick must not resurrect a deleted game.
        assertEquals(0,jdbc.queryForObject("select count(*) from t_avalon_user where provider='BOT'",Integer.class));
    }
    @Test void expiredFinishedTestGameIsPurgedWithoutTouchingHumanOnlyGame() {
        long id=lobby(5); games.start(host,id); playToFinish(id);
        long humanGame=repository.insertWaitingGame("987654",outsider,5, RoomRules.DEFAULT);
        repository.finish(humanGame,Winner.GOOD,"ASSASSINATION_MISSED",null);
        bots.cleanUp(id); assertTrue(repository.game(id,false).isPresent());
        jdbc.update("update t_avalon_game set finished_at=? where id=?",java.time.LocalDateTime.now().minusMinutes(10),id);
        bots.cleanUp(id);
        assertTrue(repository.game(id,false).isPresent());
        repository.archiveGamePlayers(id);
        bots.cleanUp(id);
        assertTrue(repository.game(id,false).isEmpty());
        assertTrue(repository.game(humanGame,false).isPresent());
        assertTrue(repository.user(outsider).isPresent());
    }
    @Test void delayedCleanupPreservesBotSettlementUntilNextDealOrRoomClosure() {
        long first = lobby(5);
        games.dealRoles(host, first);
        games.confirmRole(host, first);
        for (int i = 0; i < 4; i++) bots.act(first);
        games.startConfirmedGame(host, first);
        playToFinish(first);
        var viewer = repository.insertUser("WECHAT", "bot-viewer", "观战者");
        rooms.join(viewer, rooms.get(host, first).roomCode(), null);
        var history = context.getBean(GameHistoryService.class);
        var firstBots = repository.botUserIds(first);
        var firstRoom = rooms.get(host, first);
        long second = games.returnToLobby(host, first).roomId();
        jdbc.update("update t_avalon_game set finished_at=? where id=?", java.time.LocalDateTime.now().minusMinutes(10), first);

        bots.cleanUp(first);
        assertEquals("FINISHED", games.state(viewer, first).phase());
        assertFalse(history.timeline(viewer, first).proposals().isEmpty());
        assertThrows(BusinessException.class, () -> history.replay(host, first));

        games.dealRoles(host, second);
        bots.cleanUp(first);
        bots.cleanUp(first);
        assertTrue(repository.game(first, false).isEmpty());
        assertEquals(firstBots, repository.botUserIds(second));
        assertEquals(firstRoom.roomRootId(), rooms.current(viewer).roomRootId());
        assertEquals(second, rooms.preview(viewer, firstRoom.roomCode()).roomId());
        assertEquals(0, jdbc.queryForObject("select count(*) from t_avalon_proposal where game_id=?", Integer.class, first));
        assertEquals(0, jdbc.queryForObject("select count(*) from t_avalon_mission where game_id=?", Integer.class, first));

        games.confirmRole(host, second);
        for (int i = 0; i < 4; i++) bots.act(second);
        games.startConfirmedGame(host, second);
        playToFinish(second);
        long third = games.returnToLobby(host, second).roomId();
        games.end(host, third);
        jdbc.update("update t_avalon_game set finished_at=? where id=?", java.time.LocalDateTime.now().minusMinutes(10), second);
        bots.cleanUp(second);
        assertTrue(repository.game(second, false).isEmpty());
        assertTrue(repository.game(third, false).isEmpty());
        assertEquals(0, jdbc.queryForObject("select count(*) from t_avalon_user where provider='BOT'", Integer.class));
    }

    @Test void cleanupGuardNeverDeletesRunningOrHumanOnlyGames() {
        long id=lobby(5); games.start(host,id);
        repository.deleteBotTestGame(id);
        assertTrue(repository.game(id,false).isPresent());
        long humanGame=repository.insertWaitingGame("987654",outsider,5, RoomRules.DEFAULT);
        repository.closeGame(humanGame); repository.deleteBotTestGame(humanGame);
        assertTrue(repository.game(humanGame,false).isPresent());
    }
    @ParameterizedTest @ValueSource(strings={"ROLE_CONFIRM","TEAM_BUILDING","TEAM_VOTING","MISSION_EXECUTING","LADY_OF_LAKE","ASSASSINATION","MISSION_RESULT"})
    void hostClosesHumanOnlyGameWithoutPublicHistory(String phase) {
        long id=rooms.create(host,5,null).roomId();
        for (int i=0;i<4;i++) {
            long user=repository.insertUser("WECHAT","friend"+i,"朋友"+i);
            rooms.join(user,rooms.get(host,id).roomCode(),null);
            rooms.seat(user,id,i+2);
        }
        games.start(host,id);
        repository.setPhase(id,Phase.valueOf(phase));
        long member=repository.players(id).stream().filter(p->p.userId()!=host).findFirst().orElseThrow().userId();
        assertThrows(BusinessException.class,()->games.end(member,id));
        assertThrows(BusinessException.class,()->games.end(outsider,id));
        assertTrue(games.end(host,id).closed());
        GameRow game=repository.game(id,false).orElseThrow();
        assertEquals("CLOSED",game.status()); assertNull(game.winner());
        assertNotEquals(Phase.FINISHED,game.phase());
        assertNull(game.finishedAt());
        assertEquals(5,repository.gamePlayers(id).size());
        assertTrue(repository.players(id).isEmpty());
        assertNull(rooms.current(member));
        assertEquals(0,context.getBean(MeService.class).stats(host).totalGames());
        var history=context.getBean(MeService.class).games(host,1,10,null);
        assertEquals(0,history.total());
        assertThrows(BusinessException.class, () -> context.getBean(GameHistoryService.class).replay(host,id));
        assertThrows(BusinessException.class,()->games.confirmRole(host,id));
        assertThrows(BusinessException.class,()->games.submitTeam(host,id,List.of()));
        assertThrows(BusinessException.class,()->games.vote(host,id,VoteChoice.APPROVE));
        assertThrows(BusinessException.class,()->games.mission(host,id,MissionChoice.SUCCESS));
        assertThrows(BusinessException.class,()->games.inspectWithLady(host,id,1));
        assertThrows(BusinessException.class,()->games.assassinate(host,id,1));
        assertThrows(BusinessException.class, () -> games.end(host,id));
    }
    @Test void hostCanCloseHumanOnlyWaitingRoomWithoutCreatingGameHistory() {
        long id=rooms.create(host,5,null).roomId();
        assertTrue(games.end(host,id).closed());
        assertEquals("CLOSED",repository.game(id,false).orElseThrow().status());
        assertTrue(repository.activeGameForUser(host).isEmpty());
        assertEquals(0,context.getBean(MeService.class).games(host,1,10,null).total());
    }
    @Test void botCaptainDispatchesTheMandatoryTeamAndBotsSubmitMissionsInsteadOfVotes() {
        long id = rooms.create(host, 5, null, new RoomRules("OPEN", 3, "SEQUENTIAL")).roomId();
        for (int i = 0; i < 4; i++) rooms.addBot(host, id);
        games.start(host, id);
        games.confirmRole(host, id);
        for (int i = 0; i < 4; i++) bots.act(id);
        var home = repository.player(id, host).orElseThrow();
        repository.updateAfterRejectedTeam(id, 1, 0, home.id());
        var team = repository.gamePlayers(id).stream().filter(p -> p.userId() != host)
                .limit(2).map(GamePlayerRow::id).toList();
        var strategy = context.getBean(BotStrategy.class);
        org.mockito.Mockito.doReturn(VoteChoice.REJECT).when(strategy).vote();

        games.submitTeam(host, id, team);
        for (int attempt = 1; attempt <= 2; attempt++) {
            games.vote(host, id, VoteChoice.REJECT);
            for (int i = 0; i < 4; i++) bots.act(id);
            assertEquals(Phase.TEAM_BUILDING, repository.game(id, false).orElseThrow().phase());
            bots.act(id);
        }
        var forced = games.state(host, id);
        assertEquals("MISSION_EXECUTING", forced.phase());
        assertTrue(forced.latestVoteResult().forced());
        assertEquals(5, forced.latestVoteResult().approveCount());
        var proposal = repository.proposals(id).getLast();
        for (int i = 0; i < 2; i++) bots.act(id);
        assertEquals(0, repository.voteCount(proposal.id()));
        var mission = repository.missions(id).getFirst();
        assertTrue(repository.actionCount(mission.id()) >= 1);
    }

    @Test void allSuccessTenPlayerGameUsesOneLadyInspectionBeforeAssassination() {
        BotStrategy strategy=context.getBean(BotStrategy.class);
        org.mockito.Mockito.doReturn(VoteChoice.APPROVE).when(strategy).vote();
        org.mockito.Mockito.doReturn(MissionChoice.SUCCESS).when(strategy).mission(org.mockito.ArgumentMatchers.any());
        long id=lobby(10); games.start(host,id);
        List<GamePlayerRow> players=repository.players(id);
        List<Role> roles=GameRuleConfig.forPlayers(10).roles();
        for(int i=0;i<10;i++) repository.assignRole(id,players.get(i).id(),roles.get(i));
        repository.startGame(id,players.get(1).id(),players.get(2).id(),List.of());
        playToFinish(id);
        assertEquals(3,repository.game(id,false).orElseThrow().goodScore());
        assertEquals(1,repository.ladyActionCount(id));
        assertTrue(repository.ladyActions(id).stream().allMatch(a -> a.holderGamePlayerId()!=a.targetGamePlayerId()));
        assertNotNull(repository.game(id,false).orElseThrow().assassinationTargetGamePlayerId());
        org.mockito.Mockito.verify(strategy,org.mockito.Mockito.atLeastOnce()).target(org.mockito.ArgumentMatchers.anyList());
    }
    @Test void concurrentHostEndAndPendingBotTickAreSerializedByGameLock() throws Exception {
        long id=lobby(5); games.start(host,id);
        var executor=java.util.concurrent.Executors.newSingleThreadExecutor();
        var started=new java.util.concurrent.CountDownLatch(1);
        var transaction=new org.springframework.transaction.support.TransactionTemplate(context.getBean(DataSourceTransactionManager.class));
        java.util.concurrent.atomic.AtomicReference<java.util.concurrent.Future<?>> pending=new java.util.concurrent.atomic.AtomicReference<>();
        try {
            transaction.executeWithoutResult(status -> {
                repository.game(id,true).orElseThrow();
                pending.set(executor.submit(()-> { started.countDown(); bots.act(id); }));
                try { assertTrue(started.await(5,java.util.concurrent.TimeUnit.SECONDS)); }
                catch(InterruptedException e) { Thread.currentThread().interrupt(); throw new RuntimeException(e); }
                games.end(host,id);
            });
            pending.get().get(5,java.util.concurrent.TimeUnit.SECONDS);
            assertTrue(repository.game(id,false).isEmpty());
            assertTrue(repository.activeBotGameIds().isEmpty());
        } finally { executor.shutdownNow(); }
    }
    @Test void concurrentBotAdditionsNeverOverfillRoomAndFailuresLeaveNoOrphanAccounts() throws Exception {
        long id=rooms.create(host,5,null).roomId();
        for(int i=0;i<3;i++) rooms.addBot(host,id);
        var executor=java.util.concurrent.Executors.newFixedThreadPool(2);
        var go=new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.Callable<Boolean> add=()-> {
            go.await();
            try { rooms.addBot(host,id); return true; }
            catch(BusinessException expected) { assertEquals("房间没有空座位",expected.getMessage()); return false; }
        };
        try {
            var first=executor.submit(add); var second=executor.submit(add); go.countDown();
            assertNotEquals(first.get(5,java.util.concurrent.TimeUnit.SECONDS),second.get(5,java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(5,rooms.get(host,id).currentPlayers());
            assertEquals(4,jdbc.queryForObject("select count(*) from t_avalon_user where provider='BOT'",Integer.class));
            assertEquals(5,repository.players(id).stream().map(GamePlayerRow::seatNo).distinct().count());
        } finally { executor.shutdownNow(); }
    }
    @Test void deletingTestGameLeavesOtherGamesVotesAndPlayersUntouched() {
        long test=lobby(5); games.start(host,test);
        long real=rooms.create(outsider,5,null).roomId();
        for(int i=0;i<4;i++) {
            long user=repository.insertUser("WECHAT","real"+i,"真人"+i);
            rooms.join(user,rooms.get(outsider,real).roomCode(),null);
            rooms.seat(user,real,i+2);
        }
        games.start(outsider,real);
        for (GamePlayerRow player : repository.players(real)) games.confirmRole(player.userId(),real);
        var leader=repository.gamePlayerById(repository.game(real,false).orElseThrow().leaderGamePlayerId()).orElseThrow();
        games.submitTeam(leader.userId(),real,repository.players(real).stream().limit(2).map(GamePlayerRow::id).toList());
        games.vote(outsider,real,VoteChoice.APPROVE);
        long proposal=repository.currentProposal(real,1,1).orElseThrow().id();
        games.end(host,test);
        assertTrue(repository.game(test,false).isEmpty());
        assertEquals(Phase.TEAM_VOTING,repository.game(real,false).orElseThrow().phase());
        assertEquals(1,repository.voteCount(proposal)); assertEquals(5,repository.players(real).size());
        assertTrue(repository.user(host).isPresent()); assertTrue(repository.user(outsider).isPresent());
    }
    long humanGameWithKnownRoles() {
        long id = rooms.create(host,10,null).roomId();
        for (int i=0;i<9;i++) {
            long user = repository.insertUser("WECHAT","early-friend"+i,"朋友"+i);
            rooms.join(user,rooms.get(host,id).roomCode(),null);
            rooms.seat(user,id,i+2);
        }
        games.start(host,id);
        var players = repository.players(id);
        var roles = GameRuleConfig.forPlayers(10).roles();
        for (int i=0;i<10;i++) repository.assignRole(id,players.get(i).id(),roles.get(i));
        for (var player:players) games.confirmRole(player.userId(),id);
        return id;
    }
    @ParameterizedTest @ValueSource(strings={"TEAM_VOTING","MISSION_EXECUTING","LADY_OF_LAKE"})
    void queuedVoteMissionOrLadyCannotWriteAfterEarlyAssassinationCommits(String value) throws Exception {
        long id = humanGameWithKnownRoles();
        var players = repository.players(id);
        var assassin = players.stream().filter(p -> p.role()==Role.ASSASSIN).findFirst().orElseThrow();
        var leader = repository.gamePlayerById(repository.game(id,false).orElseThrow().leaderGamePlayerId()).orElseThrow();
        games.submitTeam(leader.userId(),id,players.stream().limit(3).map(GamePlayerRow::id).toList());
        if (!value.equals("TEAM_VOTING")) for (var p:players) games.vote(p.userId(),id,VoteChoice.APPROVE);
        if (value.equals("LADY_OF_LAKE")) repository.applyMissionScore(id,2,0,Phase.LADY_OF_LAKE);
        var before = repository.game(id,false).orElseThrow();
        var proposals = repository.proposals(id);
        var missions = repository.missions(id);
        int votes = jdbc.queryForObject("select count(*) from t_avalon_vote",Integer.class);
        var events = new java.util.concurrent.CopyOnWriteArrayList<RoomEventPublisher.RoomEvent>();
        context.addApplicationListener(event -> {
            if (event instanceof org.springframework.context.PayloadApplicationEvent<?> payload &&
                    payload.getPayload() instanceof RoomEventPublisher.RoomEvent roomEvent) events.add(roomEvent);
        });
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        var started = new java.util.concurrent.CountDownLatch(1);
        var pending = new java.util.concurrent.atomic.AtomicReference<java.util.concurrent.Future<String>>();
        var transaction = new org.springframework.transaction.support.TransactionTemplate(context.getBean(DataSourceTransactionManager.class));
        try {
            transaction.executeWithoutResult(status -> {
                repository.game(id,true).orElseThrow();
                pending.set(executor.submit(() -> {
                    started.countDown();
                    try {
                        switch (value) {
                            case "TEAM_VOTING" -> games.vote(host,id,VoteChoice.REJECT);
                            case "MISSION_EXECUTING" -> games.mission(players.getFirst().userId(),id,MissionChoice.SUCCESS);
                            default -> games.inspectWithLady(repository.gamePlayerById(before.ladyHolderGamePlayerId()).orElseThrow().userId(),id,players.getFirst().id());
                        }
                        return "unexpected-success";
                    } catch (BusinessException expected) { return expected.getCode(); }
                }));
                try {
                    assertTrue(started.await(5,java.util.concurrent.TimeUnit.SECONDS));
                    assertThrows(java.util.concurrent.TimeoutException.class,() -> pending.get().get(100,java.util.concurrent.TimeUnit.MILLISECONDS));
                } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new RuntimeException(e); }
                var state = games.startAssassination(assassin.userId(),id);
                assertEquals("ASSASSINATION",state.phase()); assertTrue(state.assassinationEarly());
                assertEquals(4,state.revealedEvilIdentities().size()); // Includes Mordred and Oberon in 10 players.
                assertTrue(events.isEmpty(),"WebSocket invalidation must wait for commit");
            });
            assertEquals("INVALID_PHASE",pending.get().get(5,java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(List.of("ASSASSINATION_STARTED"),events.stream().map(RoomEventPublisher.RoomEvent::type).toList());
            var after = repository.game(id,false).orElseThrow();
            assertEquals(Phase.ASSASSINATION,after.phase());
            assertEquals(before.goodScore(),after.goodScore()); assertEquals(before.evilScore(),after.evilScore());
            assertEquals(before.missionNo(),after.missionNo()); assertEquals(before.proposalNo(),after.proposalNo());
            assertEquals(proposals,repository.proposals(id)); assertEquals(missions,repository.missions(id));
            assertEquals(votes,jdbc.queryForObject("select count(*) from t_avalon_vote",Integer.class));
            assertEquals(0,jdbc.queryForObject("select count(*) from t_avalon_mission_action",Integer.class));
            assertEquals(0,repository.ladyActionCount(id));
        } finally { executor.shutdownNow(); }
    }
    @Test void thirdSuccessWinningLockMakesQueuedEarlyStartFailWithoutChangingNormalFinishReason() throws Exception {
        long id = humanGameWithKnownRoles();
        var players = repository.players(id);
        var assassin = players.stream().filter(p -> p.role()==Role.ASSASSIN).findFirst().orElseThrow();
        var good = players.stream().filter(p -> p.alignment()==Alignment.GOOD).limit(3).toList();
        var leader = repository.gamePlayerById(repository.game(id,false).orElseThrow().leaderGamePlayerId()).orElseThrow();
        games.submitTeam(leader.userId(),id,good.stream().map(GamePlayerRow::id).toList());
        for(var p:players) games.vote(p.userId(),id,VoteChoice.APPROVE);
        repository.applyMissionScore(id,2,0,Phase.MISSION_EXECUTING); // Task 1: no Lady before normal assassination.
        games.mission(good.get(0).userId(),id,MissionChoice.SUCCESS);
        games.mission(good.get(1).userId(),id,MissionChoice.SUCCESS);
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        var started = new java.util.concurrent.CountDownLatch(1);
        var pending = new java.util.concurrent.atomic.AtomicReference<java.util.concurrent.Future<String>>();
        var transaction = new org.springframework.transaction.support.TransactionTemplate(context.getBean(DataSourceTransactionManager.class));
        try {
            transaction.executeWithoutResult(status -> {
                repository.game(id,true).orElseThrow();
                pending.set(executor.submit(() -> {
                    started.countDown();
                    try { games.startAssassination(assassin.userId(),id); return "unexpected-success"; }
                    catch(BusinessException expected) { return expected.getCode(); }
                }));
                try { assertTrue(started.await(5,java.util.concurrent.TimeUnit.SECONDS)); }
                catch(InterruptedException e) { Thread.currentThread().interrupt(); throw new RuntimeException(e); }
                games.mission(good.get(2).userId(),id,MissionChoice.SUCCESS);
            });
            assertEquals("INVALID_PHASE",pending.get().get(5,java.util.concurrent.TimeUnit.SECONDS));
            var state = games.state(assassin.userId(),id);
            assertEquals("ASSASSINATION",state.phase()); assertFalse(state.assassinationEarly());
            assertEquals(3,state.goodScore()); assertEquals(4,state.revealedEvilIdentities().size());
            games.assassinate(assassin.userId(),id,good.stream().filter(p -> p.role()==Role.MERLIN).findFirst().orElseThrow().id());
            assertEquals("MERLIN_ASSASSINATED",repository.game(id,false).orElseThrow().finishReason());
        } finally { executor.shutdownNow(); }
    }
    @ParameterizedTest @ValueSource(strings={"MERLIN","PERCIVAL","LOYAL_SERVANT"})
    void earlyAssassinationFinishesActualGameAndKeepsInterruptedVotingUnresolved(String targetRole) {
        long id=humanGameWithKnownRoles();
        var players=repository.players(id);
        var assassin=players.stream().filter(p->p.role()==Role.ASSASSIN).findFirst().orElseThrow();
        var target=players.stream().filter(p->p.role()==Role.valueOf(targetRole)).findFirst().orElseThrow();
        var leader=repository.gamePlayerById(repository.game(id,false).orElseThrow().leaderGamePlayerId()).orElseThrow();
        games.submitTeam(leader.userId(),id,players.stream().limit(3).map(GamePlayerRow::id).toList());
        games.vote(host,id,VoteChoice.APPROVE);
        repository.applyMissionScore(id,1,0,Phase.TEAM_VOTING);
        var proposal=repository.proposals(id).getFirst();
        games.startAssassination(assassin.userId(),id);
        assertEquals("PARAM_ERROR",assertThrows(BusinessException.class,
                ()->games.assassinate(assassin.userId(),id,players.stream().filter(p->p.role()==Role.OBERON).findFirst().orElseThrow().id())).getCode());
        games.assassinate(assassin.userId(),id,target.id());
        var finished=repository.game(id,false).orElseThrow();
        assertEquals(Phase.FINISHED,finished.phase());
        assertEquals(target.role()==Role.MERLIN?Winner.EVIL:Winner.GOOD,finished.winner());
        assertEquals(target.role()==Role.MERLIN?"EARLY_MERLIN_ASSASSINATED":"EARLY_ASSASSINATION_MISSED",finished.finishReason());
        assertEquals(target.id(),finished.assassinationTargetGamePlayerId());
        assertEquals(1,finished.goodScore()); assertEquals(0,finished.evilScore());
        assertEquals(proposal,repository.proposals(id).getFirst()); assertEquals(1,repository.voteCount(proposal.id()));
        assertEquals(0,repository.missions(id).size()); // No invented result for interrupted vote.
        var state=games.state(host,id);
        assertEquals(10,state.identities().size()); assertTrue(state.revealedEvilIdentities().isEmpty());
        var replay=context.getBean(GameHistoryService.class).replay(host,id);
        assertEquals(finished.finishReason(),replay.finishReason()); assertEquals("VOTING",replay.proposals().getFirst().status());
        assertThrows(BusinessException.class,()->games.startAssassination(assassin.userId(),id));
        assertThrows(BusinessException.class,()->games.assassinate(assassin.userId(),id,target.id()));
    }
    @Test void assassinationDraftCommitBroadcastsSharedTargetWithoutAnySqlOrHistoryWrite() throws Exception {
        long id=humanGameWithKnownRoles(); var players=repository.players(id);
        var assassin=players.stream().filter(p->p.role()==Role.ASSASSIN).findFirst().orElseThrow();
        var good=players.stream().filter(p->p.alignment()==Alignment.GOOD).toList();
        games.startAssassination(assassin.userId(),id);
        var before=jdbc.queryForMap("select * from t_avalon_game where id=?",id);
        var events=new java.util.concurrent.CopyOnWriteArrayList<RoomEventPublisher.RoomEvent>();
        context.addApplicationListener((org.springframework.context.ApplicationListener<org.springframework.context.PayloadApplicationEvent<?>>)event->{
            if(event.getPayload() instanceof RoomEventPublisher.RoomEvent roomEvent && roomEvent.type().equals("ASSASSINATION_TARGET_CHANGED")) {
                assertNotNull(games.state(host,id).assassinationTarget(),"target is available before broadcasting invalidation");
                events.add(roomEvent);
            }
        });
        var tx=new org.springframework.transaction.support.TransactionTemplate(context.getBean(DataSourceTransactionManager.class));
        tx.executeWithoutResult(status->{
            var response=games.selectAssassinationTarget(assassin.userId(),id,good.getFirst().id());
            assertEquals(good.getFirst().id(),response.assassinationTarget().playerId());
            assertTrue(events.isEmpty());assertNull(games.state(host,id).assassinationTarget());
            status.setRollbackOnly();
        });
        assertTrue(events.isEmpty());assertNull(games.state(host,id).assassinationTarget());
        for(var target:good.subList(0,3)){
            var response=games.selectAssassinationTarget(assassin.userId(),id,target.id());
            for(var viewer:players)assertEquals(response.assassinationTarget(),games.state(viewer.userId(),id).assassinationTarget());
        }
        assertEquals(3,events.size());assertEquals(before,jdbc.queryForMap("select * from t_avalon_game where id=?",id));
        assertTrue(repository.proposals(id).isEmpty());assertTrue(repository.missions(id).isEmpty());
        games.assassinate(assassin.userId(),id,good.getFirst().id());
        assertEquals(Phase.FINISHED,repository.game(id,false).orElseThrow().phase());
        assertNull(games.state(host,id).assassinationTarget());
        assertEquals(good.getFirst().id(),repository.game(id,false).orElseThrow().assassinationTargetGamePlayerId());
    }
    @Test void queuedAssassinationSelectionRevalidatesAfterFinalStrikeCommits() throws Exception {
        long id=humanGameWithKnownRoles();var players=repository.players(id);
        var assassin=players.stream().filter(p->p.role()==Role.ASSASSIN).findFirst().orElseThrow();
        var good=players.stream().filter(p->p.alignment()==Alignment.GOOD).toList();
        games.startAssassination(assassin.userId(),id);games.selectAssassinationTarget(assassin.userId(),id,good.getFirst().id());
        var executor=java.util.concurrent.Executors.newSingleThreadExecutor();var started=new java.util.concurrent.CountDownLatch(1);
        var pending=new java.util.concurrent.atomic.AtomicReference<java.util.concurrent.Future<String>>();
        var tx=new org.springframework.transaction.support.TransactionTemplate(context.getBean(DataSourceTransactionManager.class));
        try{
            tx.executeWithoutResult(status->{
                repository.game(id,true).orElseThrow();
                pending.set(executor.submit(()->{started.countDown();
                    try{games.selectAssassinationTarget(assassin.userId(),id,good.get(1).id());return "unexpected-success";}
                    catch(BusinessException expected){return expected.getCode();}}));
                try{assertTrue(started.await(5,java.util.concurrent.TimeUnit.SECONDS));
                    assertThrows(java.util.concurrent.TimeoutException.class,()->pending.get().get(100,java.util.concurrent.TimeUnit.MILLISECONDS));}
                catch(InterruptedException e){Thread.currentThread().interrupt();throw new RuntimeException(e);}
                games.assassinate(assassin.userId(),id,good.getFirst().id());
            });
            assertEquals("INVALID_PHASE",pending.get().get(5,java.util.concurrent.TimeUnit.SECONDS));
            assertNull(games.state(host,id).assassinationTarget());
            assertEquals(good.getFirst().id(),repository.game(id,false).orElseThrow().assassinationTargetGamePlayerId());
        }finally{executor.shutdownNow();}
    }
    @Configuration @EnableTransactionManagement
    static class Config {
        @Bean DataSource dataSource() {
            return new DriverManagerDataSource("jdbc:h2:mem:bot_"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
        }
        @Bean DataSourceTransactionManager transactionManager(DataSource ds) { return new DataSourceTransactionManager(ds); }
        @Bean JdbcTemplate jdbc(DataSource ds) { return new JdbcTemplate(ds); }
        @Bean AvalonRepository repository(JdbcTemplate jdbc) { return new AvalonRepository(jdbc); }
        @Bean RoomEventPublisher events(org.springframework.context.ApplicationEventPublisher publisher) { return new RoomEventPublisher(publisher); }
        @Bean RoomService rooms(AvalonRepository repo,RoomEventPublisher events) { return new RoomService(repo,events); }
        @Bean GameService games(AvalonRepository repo,RoomService rooms,RoomEventPublisher events) { return new GameService(repo,rooms,new RoleVisibilityService(),events); }
        @Bean BotStrategy strategy() { return org.mockito.Mockito.spy(new BotStrategy(new Random(177))); }
        @Bean BotTurnService bots(AvalonRepository repo,GameService games,BotStrategy strategy,RoomEventPublisher events) { return new BotTurnService(repo,games,strategy,events); }
        @Bean MeService me(AvalonRepository repo,JdbcTemplate jdbc) { return new MeService(repo,jdbc); }
        @Bean GameHistoryService history(AvalonRepository repo) { return new GameHistoryService(repo); }
    }
}
