package games.strategy.triplea.ai.pro.util;

import static games.strategy.triplea.delegate.GameDataTestUtil.addTo;
import static games.strategy.triplea.delegate.GameDataTestUtil.americans;
import static games.strategy.triplea.delegate.GameDataTestUtil.armour;
import static games.strategy.triplea.delegate.GameDataTestUtil.battleship;
import static games.strategy.triplea.delegate.GameDataTestUtil.bomber;
import static games.strategy.triplea.delegate.GameDataTestUtil.british;
import static games.strategy.triplea.delegate.GameDataTestUtil.destroyer;
import static games.strategy.triplea.delegate.GameDataTestUtil.germans;
import static games.strategy.triplea.delegate.GameDataTestUtil.infantry;
import static games.strategy.triplea.delegate.GameDataTestUtil.japanese;
import static games.strategy.triplea.delegate.GameDataTestUtil.territory;
import static games.strategy.triplea.delegate.GameDataTestUtil.transport;
import static org.assertj.core.api.Assertions.assertThat;

import games.strategy.engine.data.GameData;
import games.strategy.engine.data.GamePlayer;
import games.strategy.engine.data.MoveDescription;
import games.strategy.engine.data.Route;
import games.strategy.engine.data.Territory;
import games.strategy.engine.data.TerritoryEffect;
import games.strategy.engine.data.Unit;
import games.strategy.triplea.Constants;
import games.strategy.triplea.ai.pro.ProData;
import games.strategy.triplea.ai.pro.data.ProTerritory;
import games.strategy.triplea.attachments.TerritoryAttachment;
import games.strategy.triplea.attachments.TerritoryEffectAttachment;
import games.strategy.triplea.delegate.Matches;
import games.strategy.triplea.delegate.TerritoryEffectHelper;
import games.strategy.triplea.xml.TestMapGameData;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ProMoveUtilsTest {
  private final GameData data = TestMapGameData.WW2V3_1941.getGameData();
  private final Route route = new Route(territory("Germany", data), territory("Poland", data));
  private final Unit bomber = bomber(data).create(germans(data));
  private final Unit inf = infantry(data).create(germans(data));
  private final Unit inf2 = infantry(data).create(germans(data));
  private final Unit tank = armour(data).create(germans(data));

  @BeforeEach
  void enableParatroopers() {
    germans(data).getTechAttachment().setParatroopers("true");
  }

  private List<MoveDescription> moves(final MoveDescription... moves) {
    return new ArrayList<>(List.of(moves));
  }

  @Test
  void mergeKeepsBomberAndInfantryMovesSeparate() {
    final var moves =
        moves(
            new MoveDescription(List.of(bomber), route), new MoveDescription(List.of(inf), route));

    ProMoveUtils.mergeSameRouteMoves(moves);

    assertThat(moves).hasSize(2);
  }

  @Test
  void mergeKeepsAirTransportApartFromInfantryWhenOtherUnitsAlsoMove() {
    final var moves =
        moves(
            new MoveDescription(List.of(bomber, tank), route),
            new MoveDescription(List.of(inf), route));

    ProMoveUtils.mergeSameRouteMoves(moves);

    assertThat(moves).hasSize(2);
  }

  @Test
  void mergeStillMergesInfantryAndArmourOnSameRoute() {
    final var moves =
        moves(new MoveDescription(List.of(inf), route), new MoveDescription(List.of(tank), route));

    ProMoveUtils.mergeSameRouteMoves(moves);

    assertThat(moves).hasSize(1);
    assertThat(moves.get(0).getUnits()).containsExactlyInAnyOrder(inf, tank);
  }

  @Test
  void mergeStillMergesTwoBombers() {
    final Unit bomber2 = bomber(data).create(germans(data));
    final var moves =
        moves(
            new MoveDescription(List.of(bomber), route),
            new MoveDescription(List.of(bomber2), route));

    ProMoveUtils.mergeSameRouteMoves(moves);

    assertThat(moves).hasSize(1);
  }

  @Test
  void mergeLeavesIntentionalAirliftMoveAlone() {
    final var airlift =
        new MoveDescription(List.of(bomber, inf), route, Map.of(), Map.of(bomber, List.of(inf)));
    final var moves = moves(airlift, new MoveDescription(List.of(inf2), route));

    ProMoveUtils.mergeSameRouteMoves(moves);

    assertThat(moves).hasSize(2).contains(airlift);
  }

  /**
   * Map-room#4675 signature A, on the Anniversary 1941 board: two American transports share the
   * first leg 11 SZ to 12 SZ and then part ways. Folding the first transport's 11 to 12 leg into
   * the second's put it after the first transport's own 12 to 7 and 7 to Northwestern Europe legs,
   * so the plan sailed the transport out of 12 SZ before it had got there.
   */
  @Test
  void mergeKeepsEachTransportsLegsInSailingOrder() {
    final var us = americans(data);
    final Unit transportA = transport(data).create(us);
    final Unit cargoA = infantry(data).create(us);
    final Unit transportB = transport(data).create(us);
    final Unit cargoB = infantry(data).create(us);
    final var sz11 = territory("11 Sea Zone", data);
    final var sz12 = territory("12 Sea Zone", data);
    final var moves =
        moves(
            new MoveDescription(List.of(transportA, cargoA), new Route(sz11, sz12)),
            new MoveDescription(
                List.of(transportA, cargoA), new Route(sz12, territory("7 Sea Zone", data))),
            new MoveDescription(
                List.of(cargoA),
                new Route(territory("7 Sea Zone", data), territory("Northwestern Europe", data))),
            new MoveDescription(List.of(transportB, cargoB), new Route(sz11, sz12)),
            new MoveDescription(
                List.of(transportB, cargoB), new Route(sz12, territory("13 Sea Zone", data))),
            new MoveDescription(
                List.of(cargoB),
                new Route(territory("13 Sea Zone", data), territory("France", data))));

    ProMoveUtils.mergeSameRouteMoves(moves);

    for (final Unit unit : List.of(transportA, cargoA, transportB, cargoB)) {
      final var legs = moves.stream().filter(m -> m.getUnits().contains(unit)).toList();
      for (int i = 1; i < legs.size(); i++) {
        assertThat(legs.get(i).getRoute().getStart())
            .as("%s leg %s starts where the previous leg ended", unit, i)
            .isEqualTo(legs.get(i - 1).getRoute().getEnd());
      }
    }
  }

  /// Two sea zones lie between the transport and its unload zone; a territory effect bars it from
  /// one of them.
  @ParameterizedTest
  @ValueSource(strings = {"East Canada Sea Zone", "North Atlantic Sea Zone"})
  void loadedTransportSailsAroundSeaZoneThatBarsItsType(final String barredZone) throws Exception {
    final GameData delegateTest = TestMapGameData.DELEGATE_TEST.getGameData();
    final GamePlayer british = british(delegateTest);
    final Territory barred = territory(barredZone, delegateTest);
    final Territory unloadZone = territory("West Spain Sea Zone", delegateTest);
    final Territory algeria = territory("Algeria", delegateTest);
    final Unit transport = transport(delegateTest).create(british);
    final Unit cargo = infantry(delegateTest).create(british);
    cargo.setTransportedBy(transport);
    addTo(territory("East US Sea Zone", delegateTest), List.of(transport, cargo));
    barTransportsFrom(barred, delegateTest);
    final ProData proData = new ProData();
    proData.initializeSimulation(null, delegateTest, british);
    final Map<Territory, ProTerritory> attackMap = new HashMap<>();
    final ProTerritory attack = proData.getProTerritory(attackMap, algeria);
    attack.putAmphibAttackMap(transport, List.of(cargo));
    attack.getTransportTerritoryMap().put(transport, unloadZone);

    final List<MoveDescription> moves =
        ProMoveUtils.calculateAmphibRoutes(proData, british, attackMap, true);

    assertThat(moves).last().extracting(m -> m.getRoute().getEnd()).isEqualTo(algeria);
    assertThat(moves)
        .flatExtracting(m -> m.getRoute().getAllTerritories())
        .contains(unloadZone)
        .doesNotContain(barred);
  }

  @Test
  void raidingBomberFliesToItsTarget() {
    final Territory uk = territory("United Kingdom", data);
    final Unit raider =
        territory("Germany", data).getMatches(Matches.unitIsStrategicBomber()).get(0);
    final ProData proData = germanProData();
    final Map<Territory, ProTerritory> attackMap = new HashMap<>();
    proData.getProTerritory(attackMap, uk).getBombers().add(raider);

    final List<MoveDescription> moves =
        ProMoveUtils.calculateBombingRoutes(proData, germans(data), attackMap);

    assertThat(moves).hasSize(1);
    assertThat(moves.get(0).getUnits()).containsExactly(raider);
    assertThat(moves.get(0).getRoute().getEnd()).isEqualTo(uk);
  }

  @Test
  void bombardingShipSailsToItsFiringZone() {
    final Territory firingZone = territory("9 Sea Zone", data);
    final Unit battleship = battleship(data).create(germans(data));
    addTo(territory("8 Sea Zone", data), List.of(battleship));
    final ProData proData = germanProData();
    final Map<Territory, ProTerritory> attackMap = new HashMap<>();
    proData
        .getProTerritory(attackMap, territory("United Kingdom", data))
        .getBombardTerritoryMap()
        .put(battleship, firingZone);

    final List<MoveDescription> moves =
        ProMoveUtils.calculateBombardMoveRoutes(proData, germans(data), attackMap);

    assertThat(moves).hasSize(1);
    assertThat(moves.get(0).getUnits()).containsExactly(battleship);
    assertThat(moves.get(0).getRoute().getEnd()).isEqualTo(firingZone);
  }

  /// In WW2v3 1942, sz 61 reaches sz 59 through sz 60 or sz 62; of these only sz 62 is next to
  /// Japan's factory.
  @Test
  void hardBetaShipEntersSeaBattleFromZoneNextToItsFactory() {
    final GameData ww2v3 = TestMapGameData.WW2V3_1942.getGameData();
    addTo(territory("59 Sea Zone", ww2v3), List.of(destroyer(ww2v3).create(americans(ww2v3))));

    assertThat(japaneseBattleshipRoute(new ProData(true), ww2v3, "61 Sea Zone", "59 Sea Zone"))
        .containsExactly("61 Sea Zone", "62 Sea Zone", "59 Sea Zone");
  }

  @Test
  void hardShipKeepsItsRouteIntoSeaBattle() {
    final GameData ww2v3 = TestMapGameData.WW2V3_1942.getGameData();
    addTo(territory("59 Sea Zone", ww2v3), List.of(destroyer(ww2v3).create(americans(ww2v3))));

    assertThat(japaneseBattleshipRoute(new ProData(false), ww2v3, "61 Sea Zone", "59 Sea Zone"))
        .containsExactly("61 Sea Zone", "60 Sea Zone", "59 Sea Zone");
  }

  @Test
  void hardBetaShipKeepsItsRouteWhenEnemyBlocksZoneNextToItsFactory() {
    final GameData ww2v3 = TestMapGameData.WW2V3_1942.getGameData();
    addTo(territory("59 Sea Zone", ww2v3), List.of(destroyer(ww2v3).create(americans(ww2v3))));
    addTo(territory("62 Sea Zone", ww2v3), List.of(destroyer(ww2v3).create(americans(ww2v3))));

    assertThat(japaneseBattleshipRoute(new ProData(true), ww2v3, "61 Sea Zone", "59 Sea Zone"))
        .containsExactly("61 Sea Zone", "60 Sea Zone", "59 Sea Zone");
  }

  /// From sz 50, sz 62 is a zone farther than sz 60.
  @Test
  void hardBetaShipKeepsItsRouteWhenZoneNextToItsFactoryIsFarther() {
    final GameData ww2v3 = TestMapGameData.WW2V3_1942.getGameData();
    addTo(territory("59 Sea Zone", ww2v3), List.of(destroyer(ww2v3).create(americans(ww2v3))));

    assertThat(japaneseBattleshipRoute(new ProData(true), ww2v3, "50 Sea Zone", "59 Sea Zone"))
        .containsExactly("50 Sea Zone", "60 Sea Zone", "59 Sea Zone");
  }

  @Test
  void hardBetaShipKeepsItsRouteIntoSeaZoneWithoutEnemy() {
    final GameData ww2v3 = TestMapGameData.WW2V3_1942.getGameData();

    assertThat(japaneseBattleshipRoute(new ProData(true), ww2v3, "61 Sea Zone", "59 Sea Zone"))
        .containsExactly("61 Sea Zone", "60 Sea Zone", "59 Sea Zone");
  }

  @Test
  void hardBetaShipKeepsItsRouteWhenZoneNextToItsFactoryBarsItsType() throws Exception {
    final GameData ww2v3 = TestMapGameData.WW2V3_1942.getGameData();
    addTo(territory("59 Sea Zone", ww2v3), List.of(destroyer(ww2v3).create(americans(ww2v3))));
    final Territory sz62 = territory("62 Sea Zone", ww2v3);
    final TerritoryEffect noBattleships = new TerritoryEffect("noBattleships", ww2v3);
    final var effectAttachment =
        new TerritoryEffectAttachment(
            Constants.TERRITORYEFFECT_ATTACHMENT_NAME, noBattleships, ww2v3);
    noBattleships.addAttachment(Constants.TERRITORYEFFECT_ATTACHMENT_NAME, effectAttachment);
    effectAttachment.getPropertyOrThrow("unitsNotAllowed").setValue(List.of(battleship(ww2v3)));
    final var attachment =
        new TerritoryAttachment(Constants.TERRITORY_ATTACHMENT_NAME, sz62, ww2v3);
    attachment.getPropertyOrThrow("territoryEffect").setValue(List.of(noBattleships));
    sz62.addAttachment(Constants.TERRITORY_ATTACHMENT_NAME, attachment);

    assertThat(japaneseBattleshipRoute(new ProData(true), ww2v3, "61 Sea Zone", "59 Sea Zone"))
        .containsExactly("61 Sea Zone", "60 Sea Zone", "59 Sea Zone");
  }

  /// The battleship needs a destroyer in every zone of its route; sz 62 has none.
  @Test
  void hardBetaShipKeepsItsRouteWhenZoneNextToItsFactoryLacksUnitsItNeedsToMove() throws Exception {
    final GameData ww2v3 = TestMapGameData.WW2V3_1942.getGameData();
    addTo(territory("59 Sea Zone", ww2v3), List.of(destroyer(ww2v3).create(americans(ww2v3))));
    battleship(ww2v3)
        .getUnitAttachment()
        .getPropertyOrThrow("requiresUnitsToMove")
        .setValue("destroyer");
    for (final String zone : List.of("61 Sea Zone", "60 Sea Zone", "59 Sea Zone")) {
      addTo(territory(zone, ww2v3), List.of(destroyer(ww2v3).create(japanese(ww2v3))));
    }

    assertThat(japaneseBattleshipRoute(new ProData(true), ww2v3, "61 Sea Zone", "59 Sea Zone"))
        .containsExactly("61 Sea Zone", "60 Sea Zone", "59 Sea Zone");
  }

  /// Ships capture an enemy's convoy zone as they sail through it, and can't retreat to it.
  @Test
  void hardBetaShipKeepsItsRouteWhenZoneNextToItsFactoryIsEnemyConvoyZone() throws Exception {
    final GameData ww2v3 = TestMapGameData.WW2V3_1942.getGameData();
    addTo(territory("59 Sea Zone", ww2v3), List.of(destroyer(ww2v3).create(americans(ww2v3))));
    final Territory sz62 = territory("62 Sea Zone", ww2v3);
    sz62.setOwner(americans(ww2v3));
    final var attachment =
        new TerritoryAttachment(Constants.TERRITORY_ATTACHMENT_NAME, sz62, ww2v3);
    attachment.getPropertyOrThrow("convoyRoute").setValue(true);
    sz62.addAttachment(Constants.TERRITORY_ATTACHMENT_NAME, attachment);

    assertThat(japaneseBattleshipRoute(new ProData(true), ww2v3, "61 Sea Zone", "59 Sea Zone"))
        .containsExactly("61 Sea Zone", "60 Sea Zone", "59 Sea Zone");
  }

  private static List<String> japaneseBattleshipRoute(
      final ProData proData, final GameData ww2v3, final String from, final String to) {
    final GamePlayer japanese = japanese(ww2v3);
    final Unit ship = battleship(ww2v3).create(japanese);
    addTo(territory(from, ww2v3), List.of(ship));
    proData.initializeSimulation(null, ww2v3, japanese);
    final Map<Territory, ProTerritory> attackMap = new HashMap<>();
    proData.getProTerritory(attackMap, territory(to, ww2v3)).addUnit(ship);

    final List<MoveDescription> moves =
        ProMoveUtils.calculateMoveRoutes(proData, japanese, attackMap, true);

    assertThat(moves).hasSize(1);
    return moves.get(0).getRoute().getAllTerritories().stream().map(Territory::getName).toList();
  }

  private ProData germanProData() {
    final ProData proData = new ProData();
    proData.initializeSimulation(null, data, germans(data));
    return proData;
  }

  private static void barTransportsFrom(final Territory seaZone, final GameData data)
      throws Exception {
    final var marsh = TerritoryEffectHelper.getEffects(territory("West Canada", data));
    TerritoryEffectAttachment.get(marsh.iterator().next())
        .getPropertyOrThrow("unitsNotAllowed")
        .setValue(List.of(transport(data)));
    final var attachment =
        new TerritoryAttachment(Constants.TERRITORY_ATTACHMENT_NAME, seaZone, data);
    attachment.getPropertyOrThrow("territoryEffect").setValue(List.copyOf(marsh));
    seaZone.addAttachment(Constants.TERRITORY_ATTACHMENT_NAME, attachment);
  }
}
