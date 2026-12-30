package games.strategy.triplea.ai.pro.util;

import games.strategy.engine.data.GameData;
import games.strategy.engine.data.GamePlayer;
import games.strategy.engine.data.GameState;
import games.strategy.engine.data.Route;
import games.strategy.engine.data.Territory;
import games.strategy.engine.data.Unit;
import games.strategy.engine.data.properties.GameProperties;
import games.strategy.engine.data.util.BreadthFirstSearch;
import games.strategy.triplea.Properties;
import games.strategy.triplea.ai.pro.ProData;
import games.strategy.triplea.attachments.PlayerAttachment;
import games.strategy.triplea.attachments.TerritoryAttachment;
import games.strategy.triplea.delegate.Matches;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;
import lombok.experimental.UtilityClass;
import org.triplea.java.collections.CollectionUtils;

/** Pro AI battle utilities. */
@UtilityClass
public final class ProTerritoryValueUtils {
  static final int MIN_FACTORY_CHECK_DISTANCE = 9;

  /**
   * Bonus added to territory value when an airfield is present and production {@code <=} 1.
   *
   * <p>Tuned so bases differentiate marginal low-IPC territories (Midway, Caroline Islands) without
   * adding noise to higher-IPC mainland scoring where raw IPC math dominates.
   */
  public static final double AIRFIELD_BONUS = 0.0;

  /**
   * Bonus added to territory value when a naval base is present and production {@code <=} 1.
   *
   * @see #AIRFIELD_BONUS
   */
  public static final double NAVAL_BASE_BONUS = 0.0;

  /**
   * Strategic value of an enemy zero-IPC island (Wake, Marshall, Guam, Midway, Caroline).
   *
   * <p>The production floor is {@code production * 0.5}, which is 0 when production is 0, so those
   * islands never clear the amphib keep-threshold ({@code attackValue < 2}) and the later
   * attack-result formula deletes a won landing as soon as a counterattack exists. 2.0 matches the
   * empty-island bonus that already let undefended islands onto the list, and is applied to
   * defended ones too. True Neutrals are not given this floor (#2745). Friendly islands are not
   * either (#2747).
   */
  public static final double ZERO_IPC_ISLAND_FLOOR = 2.0;

  /**
   * Land route used to measure whether a territory is an island. Passable land only; a canal
   * between two territories breaks the mass, matching {@link #findLandValue}.
   */
  private static BiPredicate<Territory, Territory> landRoute(final GamePlayer player) {
    return (t1, t2) ->
        ProMatches.territoryCanPotentiallyMoveLandUnits(player).test(t2)
            && ProMatches.noCanalsBetweenTerritories(player).test(t1, t2);
  }

  /**
   * Number of passable land territories in {@code t}'s mass, counting {@code t} itself, searched
   * out to 6 hops. {@code 1} means nothing else is reachable: a real island. A production-0
   * mainland colony such as British Guiana is much larger than 1. #2736
   */
  public static int landMassSize(final GamePlayer player, final Territory t) {
    return 1 + player.getData().getMap().getNeighbors(t, 6, landRoute(player)).size();
  }

  /** True when {@code t} is land and {@link #landMassSize} is 1. */
  public static boolean isIsland(final GamePlayer player, final Territory t) {
    return !t.isWater() && landMassSize(player, t) == 1;
  }

  // G40 represents bases as placed units: airfield (isAirBase=true) and harbour (givesMovement).
  // TerritoryAttachment.hasAirBase/hasNavalBase cover maps that use territory-attribute flags
  // instead, so we check both to be game-agnostic.
  private static boolean territoryHasAirBase(final Territory t) {
    return TerritoryAttachment.hasAirBase(t)
        || t.getUnits().stream().anyMatch(Matches.unitIsAirBase());
  }

  private static boolean territoryHasNavalBase(final Territory t) {
    return TerritoryAttachment.hasNavalBase(t)
        // Airfields also have givesMovement (to air units); exclude them so we match only
        // harbour-type units that give movement to naval units.
        || t.getUnits().stream()
            .filter(Matches.unitIsAirBase().negate())
            .anyMatch(u -> !u.getUnitAttachment().getGivesMovement().isEmpty());
  }

  /**
   * Returns the combined airfield/naval-base bonus for {@code t}, or 0 if its production exceeds 1.
   *
   * <p>The production gate ensures the bonus only differentiates marginal low-IPC territories
   * (Midway, Caroline Islands) and does not distort scoring for mainland territories where raw IPC
   * math already provides sufficient discrimination.
   *
   * <p>Single source of truth — called from {@link #findTerritoryAttackValue}, {@link
   * #findLandValue}, and {@code ProNonCombatMoveAi.prioritizeDefendOptions}.
   */
  public static double computeBaseBonus(final Territory t) {
    if (TerritoryAttachment.getProduction(t) > 1) {
      return 0.0;
    }
    return (territoryHasAirBase(t) ? AIRFIELD_BONUS : 0.0)
        + (territoryHasNavalBase(t) ? NAVAL_BASE_BONUS : 0.0);
  }

  /**
   * Returns the relative value of attacking the specified territory compared to other territories.
   */
  public static double findTerritoryAttackValue(
      final ProData proData, final GamePlayer player, final Territory t) {
    final int isEnemyFactory =
        ProMatches.territoryHasInfraFactoryAndIsEnemyLand(player).test(t) ? 1 : 0;
    double value = 3.0 * TerritoryAttachment.getProduction(t) * (isEnemyFactory + 1);
    value += computeBaseBonus(t);
    value += 3.0 * victoryCityValue(proData, t);
    if (ProUtils.isNeutralLand(t)) {
      final double strength =
          ProBattleUtils.estimateStrength(
              t, new ArrayList<>(t.getUnits()), new ArrayList<>(), false);

      // Estimate TUV swing as number of casualties * cost
      final double tuvSwing = -(strength / 8) * proData.getMinCostPerHitPoint();
      value += tuvSwing;
    }

    return value;
  }

  /**
   * What a victory city is worth in PUs when a victory-city win condition is on, so holding or
   * taking one counts toward ending the game; 0 outside Hard Beta or with no such condition.
   */
  static double victoryCityValue(final ProData proData, final Territory t) {
    if (!proData.isBeta()) {
      return 0;
    }
    final GameProperties props = t.getData().getProperties();
    if (!Properties.getTotalVictory(props)
        && !Properties.getHonorableSurrender(props)
        && !Properties.getProjectionOfPower(props)) {
      return 0;
    }
    return TerritoryAttachment.get(t).map(TerritoryAttachment::getVictoryCity).orElse(0)
        * ProCasualtyUtils.VICTORY_CITY_VALUE;
  }

  /**
   * What holding a blockade zone is worth in PUs per turn; 0 outside Hard Beta or for a sea zone
   * that isn't a blockade zone. Sums the income we would cut from adjacent enemy territories and
   * the income we would stop losing from adjacent territories of our own.
   *
   * <p>Attack side: {@code ourBlockade}, from {@link #ourBlockadePoints}, is the force we could
   * bring, capped per enemy by that enemy's adjacent production as the engine caps each player's
   * loss. Defense side: only enemy blockaders already in the zone count, since those are the ones
   * we can fight.
   */
  static double blockadeValue(
      final ProData proData, final GamePlayer player, final Territory t, final int ourBlockade) {
    if (!proData.isBeta()
        || !t.isWater()
        || !TerritoryAttachment.get(t).map(TerritoryAttachment::getBlockadeZone).orElse(false)) {
      return 0;
    }
    final boolean rollDice =
        Properties.getConvoyBlockadesRollDiceForCost(t.getData().getProperties());
    double value = 0;
    if (!isImmuneToBlockade(player)) {
      final int enemyBlockade = blockadePoints(t.getUnits(), Matches.enemyUnit(player));
      value += expectedBlockadeLoss(enemyBlockade, ownedProduction(t, player), rollDice);
    }
    if (ourBlockade > 0) {
      for (final GamePlayer enemy : t.getData().getPlayerList().getPlayers()) {
        if (Matches.isAtWar(player).test(enemy) && !isImmuneToBlockade(enemy)) {
          value += expectedBlockadeLoss(ourBlockade, ownedProduction(t, enemy), rollDice);
        }
      }
    }
    return value;
  }

  /** Blockade points of all our units at sea; 0 outside Hard Beta, which ignores blockades. */
  static int ourBlockadePoints(final ProData proData, final GamePlayer player) {
    if (!proData.isBeta()) {
      return 0;
    }
    int points = 0;
    for (final Territory t : player.getData().getMap().getTerritories()) {
      if (t.isWater()) {
        points += blockadePoints(t.getUnits(), Matches.unitIsOwnedBy(player));
      }
    }
    return points;
  }

  private static boolean isImmuneToBlockade(final GamePlayer player) {
    final PlayerAttachment attachment = PlayerAttachment.get(player);
    return attachment != null && attachment.getImmuneToBlockade();
  }

  /** Production the engine would let {@code owner} lose to a blockade of {@code zone}. */
  private static int ownedProduction(final Territory zone, final GamePlayer owner) {
    return CollectionUtils.getMatches(
            zone.getData().getMap().getNeighbors(zone),
            Matches.isTerritoryOwnedBy(owner).and(Matches.territoryCanCollectIncomeFrom(owner)))
        .stream()
        .mapToInt(TerritoryAttachment::getProduction)
        .sum();
  }

  private static int blockadePoints(final Collection<Unit> units, final Predicate<Unit> match) {
    return units.stream().filter(match).mapToInt(u -> u.getUnitAttachment().getBlockade()).sum();
  }

  /**
   * Expected production lost to a blockade, mirroring the end-of-turn rules: without dice the loss
   * is {@code blockadePoints}; with dice each point is one d6 that costs its face value on 1-3 and
   * nothing on 4-6. Either way the loss is capped at {@code maxLoss}.
   */
  static double expectedBlockadeLoss(
      final int blockadePoints, final int maxLoss, final boolean rollDice) {
    if (blockadePoints <= 0 || maxLoss <= 0) {
      return 0;
    }
    if (!rollDice) {
      return Math.min(blockadePoints, maxLoss);
    }
    // chance[i] is the probability of losing i, with maxLoss meaning "maxLoss or more"
    double[] chance = new double[maxLoss + 1];
    chance[0] = 1;
    for (int die = 0; die < blockadePoints; die++) {
      final double[] next = new double[maxLoss + 1];
      for (int lost = 0; lost <= maxLoss; lost++) {
        next[lost] += chance[lost] * 0.5;
        for (int face = 1; face <= 3; face++) {
          next[Math.min(maxLoss, lost + face)] += chance[lost] / 6;
        }
      }
      chance = next;
    }
    double expected = 0;
    for (int lost = 1; lost <= maxLoss; lost++) {
      expected += lost * chance[lost];
    }
    return expected;
  }

  /** Returns the value of each territory in {@code territoriesToCheck}. */
  public static Map<Territory, Double> findTerritoryValues(
      final ProData proData,
      final GamePlayer player,
      final List<Territory> territoriesThatCantBeHeld,
      final List<Territory> territoriesToAttack,
      final Set<Territory> territoriesToCheck) {
    final int maxLandMassSize = findMaxLandMassSize(player);
    final Map<Territory, Double> enemyCapitalsAndFactoriesMap =
        findEnemyCapitalsAndFactoriesValue(
            player, maxLandMassSize, territoriesThatCantBeHeld, territoriesToAttack);
    final int ourBlockade = ourBlockadePoints(proData, player);

    final Map<Territory, Double> territoryValueMap = new HashMap<>();
    for (final Territory t : territoriesToCheck) {
      if (!t.isWater()) {
        final double value =
            findLandValue(
                proData,
                t,
                player,
                maxLandMassSize,
                enemyCapitalsAndFactoriesMap,
                territoriesThatCantBeHeld,
                territoriesToAttack);
        territoryValueMap.put(t, value);
      }
    }

    for (final Territory t : territoriesToCheck) {
      if (t.isWater()) {
        final double value =
            findWaterValue(
                proData,
                t,
                player,
                maxLandMassSize,
                enemyCapitalsAndFactoriesMap,
                territoriesThatCantBeHeld,
                territoriesToAttack,
                territoryValueMap,
                ourBlockade);
        territoryValueMap.put(t, value);
      }
    }

    return territoryValueMap;
  }

  /** Returns the value of each sea territory in {@link ProData#getData()}. */
  public static Map<Territory, Double> findSeaTerritoryValues(
      final ProData proData,
      final GamePlayer player,
      final List<Territory> territoriesThatCantBeHeld,
      final List<Territory> territoriesToCheck) {

    // Determine value for water territories
    final Map<Territory, Double> territoryValueMap = new HashMap<>();
    final GameData data = player.getData();
    final int ourBlockade = ourBlockadePoints(proData, player);
    for (final Territory t : territoriesToCheck) {
      if (!territoriesThatCantBeHeld.contains(t)
          && t.isWater()
          && !data.getMap().getNeighbors(t, Matches.territoryIsWater()).isEmpty()) {

        // Determine sea value based on nearby convoy production
        final Set<Territory> nearbySeaTerritories =
            data.getMap().getNeighbors(t, 4, ProMatches.territoryCanMoveSeaUnits(player, true));
        final List<Territory> nearbyEnemySeaTerritories =
            CollectionUtils.getMatches(
                nearbySeaTerritories,
                ProMatches.territoryIsEnemyOrCantBeHeld(player, territoriesThatCantBeHeld));
        final double nearbySeaProductionValue =
            calculateTerritoryValueToTargets(
                t, nearbyEnemySeaTerritories, player, data, TerritoryAttachment::getProduction);

        // Determine sea value based on nearby enemy sea units
        final List<Territory> nearbyEnemySeaUnitTerritories =
            CollectionUtils.getMatches(
                nearbySeaTerritories, Matches.territoryHasEnemyUnits(player));
        final double nearbyEnemySeaUnitValue =
            calculateTerritoryValueToTargets(
                t,
                nearbyEnemySeaUnitTerritories,
                player,
                data,
                targetTerritory ->
                    targetTerritory
                        .getUnitCollection()
                        .countMatches(Matches.unitIsEnemyOf(player)));

        // Set final values
        final double value =
            100 * (nearbySeaProductionValue + blockadeValue(proData, player, t, ourBlockade))
                + nearbyEnemySeaUnitValue;
        territoryValueMap.put(t, value);
      } else if (t.isWater()) {
        territoryValueMap.put(t, 0.0);
      }
    }

    return territoryValueMap;
  }

  private static double calculateTerritoryValueToTargets(
      final Territory t,
      final List<Territory> targetTerritories,
      final GamePlayer player,
      final GameData data,
      ToIntFunction<Territory> toTargetValueFunction) {
    double territoryValue = 0;
    for (final Territory targetTerritory : targetTerritories) {
      final Optional<Route> optionalRoute =
          data.getMap()
              .getRouteForUnits(
                  t,
                  targetTerritory,
                  ProMatches.territoryCanMoveSeaUnits(player, true),
                  Set.of(),
                  player);
      if (optionalRoute.isEmpty()) {
        continue;
      }
      final int distance = optionalRoute.get().numberOfSteps();
      if (distance > 0) {
        territoryValue += toTargetValueFunction.applyAsInt(targetTerritory) / Math.pow(2, distance);
      }
    }
    return territoryValue;
  }

  static int findMaxLandMassSize(final GamePlayer player) {
    final GameState data = player.getData();
    final Predicate<Territory> cond = ProMatches.territoryCanPotentiallyMoveLandUnits(player);

    final var visited = new HashSet<Territory>();

    int maxLandMassSize = 1;
    for (final Territory t : data.getMap().getTerritories()) {
      if (!t.isWater() && !visited.contains(t)) {
        visited.add(t);
        final int[] landMassSize = new int[1];
        new BreadthFirstSearch(t, cond)
            .traverse(
                (territory, distance) -> {
                  visited.add(territory);
                  landMassSize[0]++;
                  return true;
                });
        if (landMassSize[0] > maxLandMassSize) {
          maxLandMassSize = landMassSize[0];
        }
      }
    }

    return maxLandMassSize;
  }

  static Map<Territory, Double> findEnemyCapitalsAndFactoriesValue(
      final GamePlayer player,
      final int maxLandMassSize,
      final List<Territory> territoriesThatCantBeHeld,
      final List<Territory> territoriesToAttack) {
    // Get all enemy factories and capitals (check if most territories have factories and if so
    // remove them)
    final GameState data = player.getData();
    final List<Territory> allTerritories = data.getMap().getTerritories();
    final Set<Territory> enemyCapitalsAndFactories =
        new HashSet<>(
            CollectionUtils.getMatches(
                allTerritories,
                ProMatches.territoryHasInfraFactoryAndIsOwnedByPlayersOrCantBeHeld(
                    player, ProUtils.getPotentialEnemyPlayers(player), territoriesThatCantBeHeld)));
    final int numPotentialEnemyTerritories =
        CollectionUtils.countMatches(
            allTerritories,
            Matches.isTerritoryOwnedByAnyOf(ProUtils.getPotentialEnemyPlayers(player)));
    if (enemyCapitalsAndFactories.size() * 2 >= numPotentialEnemyTerritories) {
      enemyCapitalsAndFactories.clear();
    }
    enemyCapitalsAndFactories.addAll(ProUtils.getLiveEnemyCapitals(data, player));
    enemyCapitalsAndFactories.removeAll(territoriesToAttack);

    // Find value for each enemy capital and factory
    final Map<Territory, Double> enemyCapitalsAndFactoriesMap = new HashMap<>();
    for (final Territory t : enemyCapitalsAndFactories) {
      // Get factory production if factory
      int factoryProduction = 0;
      if (ProMatches.territoryHasInfraFactoryAndIsLand().test(t)) {
        factoryProduction = TerritoryAttachment.getProduction(t);
      }

      // A liberated capital lost again pays its owner's income to the captor
      final double playerProduction =
          ProUtils.capitalValue(t, data)
              + (territoriesThatCantBeHeld.contains(t)
                  ? 0
                  : ProUtils.liberationValue(t, player, data));

      // Calculate value
      final int isNeutral = ProUtils.isNeutralLand(t) ? 1 : 0;
      final int landMassSize =
          1
              + data.getMap()
                  .getNeighbors(t, 6, ProMatches.territoryCanPotentiallyMoveLandUnits(player))
                  .size();
      final double value =
          Math.sqrt(factoryProduction + Math.sqrt(playerProduction))
              * 32
              / (1 + 3.0 * isNeutral)
              * landMassSize
              / maxLandMassSize;
      enemyCapitalsAndFactoriesMap.put(t, value);
    }

    return enemyCapitalsAndFactoriesMap;
  }

  private static double findLandValue(
      final ProData proData,
      final Territory t,
      final GamePlayer player,
      final int maxLandMassSize,
      final Map<Territory, Double> enemyCapitalsAndFactoriesMap,
      final List<Territory> territoriesThatCantBeHeld,
      final List<Territory> territoriesToAttack) {
    // True Neutrals are never (or almost never) attacked due to the cascade rule —
    // attacking any True Neutral flips every remaining True Neutral to the opposing
    // coalition, which is virtually always a net loss. Score them at zero in the
    // territoryValueMap so they don't drive sea-zone staging value (and through it
    // `needAmphibUnitValue`), which previously pulled US/UK ground forces toward the
    // Caribbean to invade South American neutrals that no one ever attacks. #2745
    if (ProUtils.isNeutralLand(t)) {
      return 0.0;
    }
    final GameData data = proData.getData();
    final BiPredicate<Territory, Territory> routeCond = landRoute(player);
    final int mass = landMassSize(player, t);

    // Can't-hold short-circuit: mainland chunks we can't hold are scored zero (no point
    // pricing how productive an enemy mainland is if we can't keep it). For island
    // territories (mass == 1) we still emit the raid-value floor — capturing
    // a can't-hold island flips its IPC and can deny enemy basing even if we lose it
    // back next turn. Without this branch the island floor below is bypassed for any
    // island the AI marks can't-hold (e.g., Guam round 1 against a stacked Japanese
    // garrison). A production*0.5 floor is still 0 for 0-IPC islands, so enemy ones
    // use ZERO_IPC_ISLAND_FLOOR. #2736
    if (territoriesThatCantBeHeld.contains(t)) {
      if (mass == 1) {
        final double productionFloor =
            TerritoryAttachment.getProduction(t) * 0.5 + computeBaseBonus(t);
        // Enemy 0-IPC islands still have raid value (deny basing, stage the next hop) even
        // when we cannot garrison them. production*0.5 is 0 for those islands. #2736
        if (Matches.isTerritoryEnemy(player).test(t) && TerritoryAttachment.getProduction(t) == 0) {
          return Math.max(productionFloor, ZERO_IPC_ISLAND_FLOOR);
        }
        return productionFloor;
      }
      return 0.0;
    }

    // Determine value based on enemy factory land distance
    final List<Double> values = new ArrayList<>();
    final Collection<Territory> nearbyEnemyCapitalsAndFactories =
        findNearbyEnemyCapitalsAndFactories(t, enemyCapitalsAndFactoriesMap.keySet());
    final Map<Territory, Integer> landDistances = new HashMap<>();
    new BreadthFirstSearch(List.of(t), routeCond)
        .traverse(
            (territory, distance) -> {
              landDistances.put(territory, distance);
              return true;
            });
    for (final Territory enemyCapitalOrFactory : nearbyEnemyCapitalsAndFactories) {
      final int distance = landDistances.getOrDefault(enemyCapitalOrFactory, -1);
      if (distance > 0) {
        values.add(enemyCapitalsAndFactoriesMap.get(enemyCapitalOrFactory) / Math.pow(2, distance));
      }
    }
    values.sort(Collections.reverseOrder());
    double capitalOrFactoryValue = 0;
    for (int i = 0; i < values.size(); i++) {
      capitalOrFactoryValue +=
          values.get(i) / Math.pow(2, i); // Decrease each additional factory value by half
    }

    // Determine value based on nearby territory production
    double nearbyEnemyValue = 0;
    final Set<Territory> nearbyTerritories = data.getMap().getNeighbors(t, 2, routeCond);
    final List<Territory> nearbyEnemyTerritories =
        CollectionUtils.getMatches(
            nearbyTerritories,
            ProMatches.territoryIsEnemyOrCantBeHeld(player, territoriesThatCantBeHeld));
    nearbyEnemyTerritories.removeAll(territoriesToAttack);
    for (final Territory nearbyEnemyTerritory : nearbyEnemyTerritories) {
      final int distance = landDistances.getOrDefault(nearbyEnemyTerritory, -1);
      if (distance > 0) {
        double value =
            TerritoryAttachment.getProduction(nearbyEnemyTerritory)
                + victoryCityValue(proData, nearbyEnemyTerritory)
                + ProNationalObjectiveUtils.value(proData, player, nearbyEnemyTerritory);
        if (ProUtils.isNeutralLand(nearbyEnemyTerritory)) {
          // True Neutrals contribute almost nothing to nearby-territory value because
          // the cascade rule makes them un-attackable in practice. The previous /3
          // discount was too generous and let SA neutrals inflate Caribbean staging. #2745
          value = findTerritoryAttackValue(proData, player, nearbyEnemyTerritory) / 30;
        } else if (ProMatches.territoryIsAlliedLandAndHasNoEnemyNeighbors(player)
            .test(nearbyEnemyTerritory)) {
          value *= 0.1; // reduce value for can't hold amphib allied territories
        }
        if (value > 0) {
          nearbyEnemyValue += (value / Math.pow(2, distance));
        }
      }
    }
    double value = nearbyEnemyValue * mass / maxLandMassSize + capitalOrFactoryValue;
    if (ProMatches.territoryHasInfraFactoryAndIsLand().test(t)) {
      value *= 1.1; // prefer territories with factories
    }

    // Island territories (no land-accessible neighbors within 6 hops) produce value=0 from
    // the proximity math regardless of their production, because all distance calculations
    // use land-only routing. Apply a production-based floor so islands aren't silently zeroed
    // in the hold-value map and discarded before amphibious planning considers them.
    //
    // Scoped to *attack candidates* only (enemy-owned or can't-be-held) — friendly islands
    // already have their own defense scoring path and shouldn't appear in the amphib
    // destination set via this floor. Pre-scoping the floor was inflating West Indies (UK,
    // production=1) to 0.5, which then dominated US East Coast amphib unload destinations
    // when no enemy target was within range. #2747
    final boolean isAttackCandidate =
        ProMatches.territoryIsEnemyOrCantBeHeld(player, territoriesThatCantBeHeld).test(t);
    if (mass == 1
        && Matches.isTerritoryEnemy(player).test(t)
        && TerritoryAttachment.getProduction(t) == 0) {
      value = Math.max(value, ZERO_IPC_ISLAND_FLOOR);
    } else if (mass == 1 && isAttackCandidate) {
      value = Math.max(value, TerritoryAttachment.getProduction(t) * 0.5);
    }

    // Prefer base-bearing low-IPC territories (e.g. Midway, Caroline Islands): airfields extend
    // fighter/bomber range; naval bases extend fleet range and enable repairs. The production gate
    // (production <= 1) ensures the bonus only differentiates marginal islands without distorting
    // mainland scoring where raw IPC math already provides sufficient discrimination.
    value += computeBaseBonus(t);

    return value;
  }

  private static double findWaterValue(
      final ProData proData,
      final Territory t,
      final GamePlayer player,
      final int maxLandMassSize,
      final Map<Territory, Double> enemyCapitalsAndFactoriesMap,
      final List<Territory> territoriesThatCantBeHeld,
      final List<Territory> territoriesToAttack,
      final Map<Territory, Double> territoryValueMap,
      final int ourBlockade) {
    final GameState data = proData.getData();
    if (territoriesThatCantBeHeld.contains(t)
        || data.getMap().getNeighbors(t, Matches.territoryIsWater()).isEmpty()) {
      return 0.0;
    }

    // Determine value based on enemy factory distance
    final List<Double> values = new ArrayList<>();
    final Collection<Territory> nearbyEnemyCapitalsAndFactories =
        findNearbyEnemyCapitalsAndFactories(t, enemyCapitalsAndFactoriesMap.keySet());
    for (final Territory enemyCapitalOrFactory : nearbyEnemyCapitalsAndFactories) {
      final Optional<Route> optionalRoute =
          data.getMap()
              .getRouteForUnits(
                  t,
                  enemyCapitalOrFactory,
                  ProMatches.territoryCanMoveSeaUnits(player, true),
                  Set.of(),
                  player);
      if (optionalRoute.isEmpty()) {
        continue;
      }
      final int distance = optionalRoute.get().numberOfSteps();
      if (distance > 0) {
        values.add(enemyCapitalsAndFactoriesMap.get(enemyCapitalOrFactory) / Math.pow(2, distance));
      }
    }
    values.sort(Collections.reverseOrder());
    double capitalOrFactoryValue = 0;
    for (int i = 0; i < values.size(); i++) {
      capitalOrFactoryValue +=
          values.get(i) / Math.pow(2, i); // Decrease each additional factory value by half
    }

    // Determine value based on nearby territory production
    double nearbyLandValue = 0;
    final Set<Territory> nearbyTerritories =
        data.getMap()
            .getNeighborsIgnoreEnd(t, 3, ProMatches.territoryCanMoveSeaUnits(player, true));
    final List<Territory> nearbyLandTerritories =
        CollectionUtils.getMatches(
            nearbyTerritories, ProMatches.territoryCanPotentiallyMoveLandUnits(player));
    nearbyLandTerritories.removeAll(territoriesToAttack);
    for (final Territory nearbyLandTerritory : nearbyLandTerritories) {
      final Optional<Route> optionalRoute =
          data.getMap()
              .getRouteForUnits(
                  t,
                  nearbyLandTerritory,
                  ProMatches.territoryCanMoveSeaUnits(player, true),
                  Set.of(),
                  player);
      if (optionalRoute.isEmpty()) {
        continue;
      }
      final int distance = optionalRoute.get().numberOfSteps();
      if (distance > 0 && distance <= 3) {
        final boolean attackRelevant =
            ProMatches.territoryIsEnemyOrCantBeHeld(player, territoriesThatCantBeHeld)
                .test(nearbyLandTerritory);
        if (attackRelevant) {
          double value =
              TerritoryAttachment.getProduction(nearbyLandTerritory)
                  + victoryCityValue(proData, nearbyLandTerritory)
                  + ProNationalObjectiveUtils.value(proData, player, nearbyLandTerritory);
          if (ProUtils.isNeutralLand(nearbyLandTerritory)) {
            // True Neutrals contribute almost nothing to sea-zone staging value because
            // the cascade rule makes them un-attackable in practice. Previously this
            // summed full attack-value (3 × production), making Caribbean sea zones
            // hugely attractive to transports because of nearby South American
            // neutrals — pulling US/UK ground forces toward staging that never lands. #2745
            value = findTerritoryAttackValue(proData, player, nearbyLandTerritory) / 30;
          }
          nearbyLandValue += value;
        }
        if (!territoryValueMap.containsKey(nearbyLandTerritory)) {
          final double value =
              findLandValue(
                  proData,
                  nearbyLandTerritory,
                  player,
                  maxLandMassSize,
                  enemyCapitalsAndFactoriesMap,
                  territoriesThatCantBeHeld,
                  territoriesToAttack);
          territoryValueMap.put(nearbyLandTerritory, value);
        }
        // Friendly coasts stay in the value map for land moves. They must not raise the
        // sea zone: a canal hub such as 64 Sea Zone sees more friendly land within 3 steps
        // than 101 Sea Zone and was outranking the fleet's current water. #2745
        if (attackRelevant) {
          nearbyLandValue += territoryValueMap.get(nearbyLandTerritory);
        }
      }
    }

    return capitalOrFactoryValue / 100
        + nearbyLandValue / 10
        + blockadeValue(proData, player, t, ourBlockade);
  }

  /**
   * Finds enemy capitals / factories from a list that are "nearby" a given territory.
   *
   * <p>If any of the target territories exist within a distance of 9, returns the subset that do.
   * Otherwise, proceeds to check the territories at each subsequent distance until at least one
   * capital is found.
   *
   * <p>Note: This is an optimized version of a previous, much slower algorithm that has been
   * designed to keep the original behavior, but tuned for speed.
   *
   * @param startTerritory The territory from where to start the search.
   * @param enemyCapitalsAndFactories The territories to search for.
   * @return Subset of enemyCapitalsAndFactories that were found.
   */
  static Collection<Territory> findNearbyEnemyCapitalsAndFactories(
      final Territory startTerritory, final Set<Territory> enemyCapitalsAndFactories) {
    final var found = new HashSet<Territory>();
    new BreadthFirstSearch(startTerritory)
        .traverse(
            new BreadthFirstSearch.Visitor() {
              int currentDistance = -1;

              @Override
              public boolean visit(Territory territory, int distance) {
                if (enemyCapitalsAndFactories.contains(territory)) {
                  found.add(territory);
                }
                if (distance != currentDistance) {
                  currentDistance = distance;
                  // When we reach a new distance, check if we should end the search.
                  return shouldContinueSearch();
                }
                return true;
              }

              public boolean shouldContinueSearch() {
                return currentDistance <= MIN_FACTORY_CHECK_DISTANCE || found.isEmpty();
              }
            });
    return found;
  }
}
