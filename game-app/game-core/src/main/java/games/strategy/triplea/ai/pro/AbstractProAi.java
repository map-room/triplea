package games.strategy.triplea.ai.pro;

import games.strategy.engine.data.GameData;
import games.strategy.engine.data.GamePlayer;
import games.strategy.engine.data.GameSequence;
import games.strategy.engine.data.GameState;
import games.strategy.engine.data.GameStep;
import games.strategy.engine.data.Territory;
import games.strategy.engine.data.Unit;
import games.strategy.engine.delegate.IDelegateBridge;
import games.strategy.engine.framework.GameDataManager;
import games.strategy.engine.framework.GameDataUtils;
import games.strategy.triplea.Properties;
import games.strategy.triplea.ai.AbstractAi;
import games.strategy.triplea.ai.pro.data.PlaceTerritorySnapshot;
import games.strategy.triplea.ai.pro.data.ProBattleResult;
import games.strategy.triplea.ai.pro.data.ProPlaceTerritory;
import games.strategy.triplea.ai.pro.data.ProPurchaseTerritory;
import games.strategy.triplea.ai.pro.data.ProResourceTracker;
import games.strategy.triplea.ai.pro.data.ProSessionSnapshot;
import games.strategy.triplea.ai.pro.data.ProSplitResourceTracker;
import games.strategy.triplea.ai.pro.data.ProTerritory;
import games.strategy.triplea.ai.pro.data.ProTerritoryManager;
import games.strategy.triplea.ai.pro.data.ProTerritorySnapshot;
import games.strategy.triplea.ai.pro.data.PurchaseTerritorySnapshot;
import games.strategy.triplea.ai.pro.logging.ProLogUi;
import games.strategy.triplea.ai.pro.logging.ProLogger;
import games.strategy.triplea.ai.pro.simulate.ProDummyDelegateBridge;
import games.strategy.triplea.ai.pro.simulate.ProSimulateTurnUtils;
import games.strategy.triplea.ai.pro.util.MovementRestrictionLifter;
import games.strategy.triplea.ai.pro.util.ProBattleUtils;
import games.strategy.triplea.ai.pro.util.ProCasualtyUtils;
import games.strategy.triplea.ai.pro.util.ProMatches;
import games.strategy.triplea.ai.pro.util.ProOddsCalculator;
import games.strategy.triplea.ai.pro.util.ProPurchaseUtils;
import games.strategy.triplea.ai.pro.util.ProTransportUtils;
import games.strategy.triplea.ai.pro.util.WarProductionApplier;
import games.strategy.triplea.attachments.PoliticalActionAttachment;
import games.strategy.triplea.delegate.AbstractMoveDelegate;
import games.strategy.triplea.delegate.DiceRoll;
import games.strategy.triplea.delegate.Matches;
import games.strategy.triplea.delegate.PoliticsDelegate;
import games.strategy.triplea.delegate.battle.AirBattle;
import games.strategy.triplea.delegate.battle.BattleDelegate;
import games.strategy.triplea.delegate.battle.IBattle;
import games.strategy.triplea.delegate.battle.IBattle.BattleType;
import games.strategy.triplea.delegate.data.CasualtyDetails;
import games.strategy.triplea.delegate.data.CasualtyList;
import games.strategy.triplea.delegate.remote.IAbstractPlaceDelegate;
import games.strategy.triplea.delegate.remote.IMoveDelegate;
import games.strategy.triplea.delegate.remote.IPurchaseDelegate;
import games.strategy.triplea.delegate.remote.ITechDelegate;
import games.strategy.triplea.odds.calculator.IBattleCalculator;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import javax.annotation.Nullable;
import lombok.Getter;
import org.triplea.java.collections.CollectionUtils;
import org.triplea.util.Tuple;

/** Pro AI. */
public abstract class AbstractProAi extends AbstractAi {

  /** Enemy win percentage at or above which a landing territory counts as lost. */
  private static final double AIR_DECIDES_THRESHOLD = 50;

  @Getter private final ProOddsCalculator calc;
  @Getter private final ProData proData;

  // Phases
  private final ProCombatMoveAi combatMoveAi;
  private final ProNonCombatMoveAi nonCombatMoveAi;
  private final ProPurchaseAi purchaseAi;

  ProPurchaseAi getPurchaseAi() {
    return purchaseAi;
  }

  private final ProRetreatAi retreatAi;
  private final ProScrambleAi scrambleAi;
  private final ProPoliticsAi politicsAi;

  // Data shared across phases
  private Map<Territory, ProTerritory> storedCombatMoveMap;
  private Map<Territory, ProTerritory> storedFactoryMoveMap;
  private Map<Territory, ProPurchaseTerritory> storedPurchaseTerritories;
  private List<PoliticalActionAttachment> storedPoliticalActions;
  private List<Territory> storedStrafingTerritories;
  // The combat move plan's can-hold verdict per attacked territory name.
  private Map<String, Boolean> plannedCanHold = Map.of();
  // Planned strafes: attacked territory name -> rounds to fight before retreating.
  private Map<String, Integer> storedStrafeRetreats = Map.of();

  // Sidecar-injected split-economy state for British. Set via
  // setBritishEconomySplit before invokePurchaseForSidecar; consumed by
  // createResourceTracker. Clearing between turns is not necessary — the
  // setter is called every British purchase turn with current values.
  private int britishEuropePus;
  private int britishPacificPus;
  private Map<Territory, ProSplitResourceTracker.Pool> britishPoolByTerritory = new HashMap<>();
  private boolean britishSplitEconomyActive;

  // Sidecar mode: skip the politics step in purchase()'s simulation loop.
  // Politics has already executed on the session GameData before purchase runs;
  // re-rolling here would speculatively declare additional wars not present in
  // the real state, inflating attack-option scoring and producing unplaceable
  // purchases (e.g. a factory_minor for a UK-owned territory when no UK war was
  // declared). Default true preserves full-game TripleA behaviour.
  private boolean simulatePoliticsInPurchase = true;

  public AbstractProAi(
      final String name,
      final IBattleCalculator battleCalculator,
      final ProData proData,
      final String playerLabel) {
    super(name, playerLabel);
    this.proData = proData;
    calc = new ProOddsCalculator(battleCalculator);
    combatMoveAi =
        new ProCombatMoveAi(this, proData.isBeta() ? ProCombatMoveAi.BATTLE_SET_TRIALS : 0);
    nonCombatMoveAi = new ProNonCombatMoveAi(this);
    purchaseAi = new ProPurchaseAi(this);
    retreatAi = new ProRetreatAi(this);
    scrambleAi = new ProScrambleAi(this);
    politicsAi = new ProPoliticsAi(this);
    storedCombatMoveMap = null;
    storedFactoryMoveMap = null;
    storedPurchaseTerritories = null;
    storedPoliticalActions = null;
    storedStrafingTerritories = new ArrayList<>();
    simulatePoliticsInPurchase = true;
  }

  @Override
  protected boolean choosesBombingTargetsByValue() {
    return proData.isBeta();
  }

  @Override
  public void stopGame() {
    super.stopGame(); // absolutely MUST call super.stopGame() first
    calc.stop();
  }

  public void initializeData() {
    proData.initialize(this);
  }

  public void setStoredStrafingTerritories(final List<Territory> strafingTerritories) {
    storedStrafingTerritories = strafingTerritories;
  }

  /** The territories the last combat-move plan attacks without retreating. Never null. */
  public List<Territory> getStoredStrafingTerritories() {
    return storedStrafingTerritories != null ? storedStrafingTerritories : List.of();
  }

  /**
   * The attacks to retreat from once that many rounds are fought, by territory name. Never null.
   */
  public Map<String, Integer> getStoredStrafeRetreats() {
    return storedStrafeRetreats;
  }

  public List<PoliticalActionAttachment> getStoredPoliticalActions() {
    return storedPoliticalActions;
  }

  public void clearStoredPoliticalActions() {
    storedPoliticalActions = null;
  }

  /**
   * Stateless-sidecar guarantee: clear every cross-phase {@code stored*} planning map on this ProAi
   * instance so the next sidecar dispatch becomes a pure function of (gamestate, seed) rather than
   * carrying state from the prior call on the same session.
   *
   * <p>Used by sidecar executors implementing the #2386 stateless-sidecar campaign: instead of
   * restoring {@code storedFactoryMoveMap} / {@code storedPurchaseTerritories} from a {@link
   * ProSessionSnapshot}, the executor calls this method then dispatches the {@code invoke*} entry
   * point — which falls through to the path {@code ProNonCombatMoveAi#simulateNonCombatMove} uses
   * (rebuild factoryMoveMap internally; estimate cantMove units via {@code
   * findMaxPurchaseDefenders}).
   */
  public void clearStoredMovePlans() {
    storedFactoryMoveMap = null;
    storedPurchaseTerritories = null;
    storedCombatMoveMap = null;
    storedPoliticalActions = null;
  }

  /**
   * Sidecar-only toggle: disable the politics step inside {@link #purchase}'s turn-simulation loop.
   * The sidecar's bot calls {@code kind=politics} before {@code kind=purchase}, so by the time
   * {@code purchase} runs, real politics has already executed on the session GameData and the
   * cloned {@code dataCopy} inherits the post-politics relationships. Re-rolling politics in
   * simulation would only speculate wrongly. Default {@code true} preserves full-game behaviour.
   */
  public void setSimulatePoliticsInPurchase(final boolean simulate) {
    this.simulatePoliticsInPurchase = simulate;
  }

  /** Package-private — visible to unit tests only. */
  boolean isSimulatePoliticsInPurchase() {
    return simulatePoliticsInPurchase;
  }

  /**
   * Tell this ProAi instance that the next British purchase should use a split resource tracker
   * with the given pool balances and territory mapping. Called by the sidecar's PurchaseExecutor
   * from the wire state before invoking purchase planning. Has no effect for non-British players —
   * the active check lives in {@link #createResourceTracker(GamePlayer, GameState)}.
   */
  public void setBritishEconomySplit(
      final int europePus,
      final int pacificPus,
      final Map<Territory, ProSplitResourceTracker.Pool> poolByTerritory) {
    this.britishEuropePus = europePus;
    this.britishPacificPus = pacificPus;
    this.britishPoolByTerritory = poolByTerritory;
    this.britishSplitEconomyActive = true;
  }

  /**
   * Construct the {@link ProResourceTracker} for a purchase-planning pass. Returns a {@link
   * ProSplitResourceTracker} when British is the active player AND {@link #setBritishEconomySplit}
   * has been called since the last reset; otherwise the unified {@link ProResourceTracker} matching
   * current TripleA behavior.
   */
  public ProResourceTracker createResourceTracker(final GamePlayer player, final GameState data) {
    if (britishSplitEconomyActive && "British".equals(player.getName())) {
      return new ProSplitResourceTracker(
          britishEuropePus, britishPacificPus, britishPoolByTerritory, data);
    }
    return new ProResourceTracker(player);
  }

  /**
   * Deducts factory-repair PU costs from {@link #britishEuropePus} or {@link #britishPacificPus}
   * according to the pool each repaired territory maps to. Must be called after {@link
   * ProPurchaseAi#repair} and before {@link #createResourceTracker} so the split tracker is seeded
   * with post-repair balances (#2608).
   */
  private void deductRepairsFromBritishPools(final Map<Territory, Integer> repairCostByTerritory) {
    for (final Map.Entry<Territory, Integer> entry : repairCostByTerritory.entrySet()) {
      final ProSplitResourceTracker.Pool pool =
          britishPoolByTerritory.getOrDefault(entry.getKey(), ProSplitResourceTracker.Pool.EUROPE);
      if (pool == ProSplitResourceTracker.Pool.EUROPE) {
        britishEuropePus -= entry.getValue();
      } else {
        britishPacificPus -= entry.getValue();
      }
    }
  }

  /** Attacks to retreat from once that many rounds are fought, by territory name. */
  public void setStoredStrafeRetreats(final Map<String, Integer> strafeRetreats) {
    storedStrafeRetreats = Map.copyOf(strafeRetreats);
  }

  /**
   * Drops the move plans {@link #purchase} stores for this turn's moves, for a subclass that makes
   * moves of its own: a stale plan would otherwise be replayed on a board it no longer fits.
   */
  protected void discardStoredMovePlans() {
    storedCombatMoveMap = null;
    storedFactoryMoveMap = null;
  }

  /** Drops the placement plan {@link #purchase} stores for {@link #place}, likewise. */
  protected void discardStoredPurchasePlan() {
    storedPurchaseTerritories = null;
  }

  /**
   * Some implementations of {@link IBattleCalculator} do require setting a GameData instance before
   * actually being able to run properly. This method should take care of that.
   */
  protected abstract void prepareData(GameData data);

  @Override
  protected void move(
      final boolean nonCombat,
      final IMoveDelegate moveDel,
      final GameData data,
      final GamePlayer player) {
    final Instant start = Instant.now();
    ProLogUi.notifyStartOfRound(data, player);
    initializeData();
    prepareData(data);
    boolean didCombatMove = false;
    boolean didNonCombatMove = false;
    if (nonCombat) {
      nonCombatMoveAi.doNonCombatMove(storedFactoryMoveMap, storedPurchaseTerritories, moveDel);
      storedFactoryMoveMap = null;
      didNonCombatMove = true;
    } else {
      if (storedCombatMoveMap == null) {
        rememberCanHold(combatMoveAi.doCombatMove(moveDel));
      } else {
        combatMoveAi.doMove(storedCombatMoveMap, moveDel, data, player);
        storedCombatMoveMap = null;
      }
      didCombatMove = true;
      // Some maps only have a single "combat" move phase. For these, do "non-combat" moves too,
      // after combat moves.
      if (!hasNonCombatMove(getGameStepsForPlayer(data, player, 0))) {
        nonCombatMoveAi.doNonCombatMove(storedFactoryMoveMap, storedPurchaseTerritories, moveDel);
        storedFactoryMoveMap = null;
        didNonCombatMove = true;
      }
    }

    Duration delta = Duration.between(start, Instant.now());
    ProLogger.info(
        String.format(
            "%s move (didCombatMove=%s  didNonCombatMove=%s) time=%s",
            player.getName(), didCombatMove, didNonCombatMove, delta.toMillis()));
  }

  @Override
  protected void purchase(
      final boolean purchaseForBid,
      final int pusToSpend,
      final IPurchaseDelegate purchaseDelegate,
      final GameData data,
      final GamePlayer player) {
    final long start = System.currentTimeMillis();
    ProLogUi.notifyStartOfRound(data, player);
    initializeData();
    // The game skips a step in which the player can't do anything, so an earlier turn's plan may
    // still be there.
    discardStoredMovePlans();
    storedPoliticalActions = null;
    if (pusToSpend <= 0) {
      return;
    }
    if (purchaseForBid) {
      prepareData(data);
      List<ProBidPlanner.Placement> bidPlan = List.of();
      if (proData.isBeta()) {
        bidPlan =
            // By the rules alone: it plans dozens of combat moves
            new ProBidPlanner(this, proData, calc, new ProCombatMoveAi(this))
                .plan(data, player, pusToSpend);
        initializeData();
        prepareData(data);
      }
      storedPurchaseTerritories = purchaseAi.bid(pusToSpend, purchaseDelegate, data, bidPlan);
    } else {
      // Repair factories; deduct from the British split pools so createResourceTracker() seeds
      // the correct per-pool budget (#2608 — repair PUs were charged to a pool-mapped territory
      // but britishEuropePus/britishPacificPus were never decremented, causing the planner to
      // over-allocate the europe pool).
      final Map<Territory, Integer> repairCostByTerritory =
          purchaseAi.repair(pusToSpend, purchaseDelegate, data, player);
      if (britishSplitEconomyActive && "British".equals(player.getName())) {
        deductRepairsFromBritishPools(repairCostByTerritory);
      }

      // Check if any place territories exist
      final Map<Territory, ProPurchaseTerritory> purchaseTerritories =
          ProPurchaseUtils.findPurchaseTerritories(proData, player);
      final List<Territory> possibleFactoryTerritories =
          CollectionUtils.getMatches(
              data.getMap().getTerritories(),
              ProMatches.territoryHasNoInfraFactoryAndIsOwnedLand(player)
                  .and(ProMatches.territoryIsNotConqueredUnlessPlacementCapturedAllowed(player)));
      if (purchaseTerritories.isEmpty() && possibleFactoryTerritories.isEmpty()) {
        ProLogger.info("No possible place or factory territories owned so exiting purchase logic");
        return;
      }
      ProLogger.info("Starting simulation for purchase phase");

      // Setup data copy and delegates
      final GameData dataCopy = copyData(data);
      if (dataCopy == null) {
        return;
      }
      final GamePlayer playerCopy = dataCopy.getPlayerList().getPlayerId(player.getName());
      final AbstractMoveDelegate moveDel = dataCopy.getMoveDelegate();
      final IDelegateBridge bridge = new ProDummyDelegateBridge(this, playerCopy, dataCopy);
      moveDel.setDelegateBridgeAndPlayer(bridge);

      // Simulate the next phases until place/end of turn is reached then use simulated data for
      // purchase
      final GameSequence sequence = dataCopy.getSequence();
      final int nextStepIndex = sequence.getStepIndex() + 1;
      final List<GameStep> gameSteps = getGameStepsForPlayer(dataCopy, playerCopy, nextStepIndex);
      for (final GameStep step : gameSteps) {
        sequence.setStepIndex(sequence.getSteps().indexOf(step));
        final String stepName = step.getName();
        ProLogger.info("Simulating phase: " + stepName);
        if (GameStep.isNonCombatMoveStepName(stepName)) {
          proData.initializeSimulation(this, dataCopy, playerCopy);
          final Map<Territory, ProTerritory> factoryMoveMap =
              nonCombatMoveAi.simulateNonCombatMove(moveDel);
          if (storedFactoryMoveMap == null) {
            storedFactoryMoveMap =
                ProSimulateTurnUtils.transferMoveMap(proData, factoryMoveMap, data, player);
          }
          if (proData.isBeta() && storedCombatMoveMap != null) {
            proData.initializeSimulation(this, data, player);
            combatMoveAi.sendIdlePlanesOnTheWay(
                storedCombatMoveMap, findPlanes(dataCopy, data, player), data, player);
          }
        } else if (GameStep.isCombatMoveStepName(stepName)
            && !GameStep.isAirborneCombatMoveStepName(stepName)) {
          proData.initializeSimulation(this, dataCopy, playerCopy);
          final Map<Territory, ProTerritory> moveMap = combatMoveAi.doCombatMove(moveDel);
          if (storedCombatMoveMap == null) {
            // transferMoveMap drops canHold, so keep the plan's verdicts by territory name.
            rememberCanHold(moveMap);
            storedCombatMoveMap =
                ProSimulateTurnUtils.transferMoveMap(proData, moveMap, data, player);
          }
          // Some maps only have a combat move. For these, do both types of moves during this phase.
          if (!hasNonCombatMove(gameSteps)) {
            // Copy the data so we can simulate battles on it, in order to choose our "non combat"
            // moves based on that (estimated) board state.
            final GameData dataCopy2 = copyData(data);
            if (dataCopy2 == null) {
              return;
            }
            final GamePlayer playerCopy2 = dataCopy2.getPlayerList().getPlayerId(player.getName());
            proData.initializeSimulation(this, dataCopy2, playerCopy2);
            ProSimulateTurnUtils.simulateBattles(
                proData, dataCopy2, playerCopy2, bridge, calc, storedStrafeRetreats);
            proData.initializeSimulation(this, dataCopy2, playerCopy2);
            Map<Territory, ProTerritory> factoryMoveMap =
                nonCombatMoveAi.simulateNonCombatMove(moveDel);
            if (storedFactoryMoveMap == null) {
              storedFactoryMoveMap =
                  ProSimulateTurnUtils.transferMoveMap(proData, factoryMoveMap, data, player);
            }
          }
        } else if (GameStep.isBattleStepName(stepName)) {
          proData.initializeSimulation(this, dataCopy, playerCopy);
          ProSimulateTurnUtils.simulateBattles(
              proData, dataCopy, playerCopy, bridge, calc, storedStrafeRetreats);
        } else if (GameStep.isPlaceStepName(stepName) || GameStep.isEndTurnStepName(stepName)) {
          proData.initializeSimulation(this, dataCopy, player);
          storedPurchaseTerritories = purchaseAi.purchase(purchaseDelegate, data);
          break;
        } else if (GameStep.isPoliticsStepName(stepName)) {
          if (!simulatePoliticsInPurchase) {
            // Sidecar mode: real politics already executed on the session's GameData before this
            // purchase call. dataCopy inherits the post-politics relationships. Re-rolling politics
            // in simulation would speculate additional wars, inflating attack-option scoring.
            continue;
          }
          proData.initializeSimulation(this, dataCopy, playerCopy);
          // Can only do politics if this player still owns its capital.
          if (proData.getMyCapital() == null || proData.getMyCapital().isOwnedBy(player)) {
            final PoliticsDelegate politicsDelegate = dataCopy.getPoliticsDelegate();
            politicsDelegate.setDelegateBridgeAndPlayer(bridge);
            final List<PoliticalActionAttachment> actions = politicsAi.politicalActions();
            if (storedPoliticalActions == null) {
              storedPoliticalActions =
                  actions.stream()
                      .map(action -> PoliticalActionAttachment.get(player, action.getNameOrThrow()))
                      .toList();
            }
            // The wars just declared on the copy lift movement restrictions that the XML lifts
            // with a trigger ("before:<nation>CombatMove"); the copy's combat move is next, and
            // no trigger fires in a simulation (map-room#4733).
            MovementRestrictionLifter.apply(dataCopy);
          }
          // This player's wars just declared on the copy upgrade that player's minor ICs that
          // the XML upgrades after its politics step. purchase() reads this copy's factory
          // capacity. No trigger fires in a simulation (map-room#4754). Deleting this call
          // fails WarProductionStandIn4754Test.seed1UsAtWarBuysForThirtyCapacity.
          WarProductionApplier.apply(dataCopy, playerCopy);
        }
      }
    }
    ProLogger.info(player.getName() + " time for purchase=" + (System.currentTimeMillis() - start));
  }

  /**
   * Public bridge to the {@code protected} {@link #purchase} entry point for the AI sidecar.
   *
   * <p>The sidecar's {@code PurchaseExecutor} lives in a separate package ({@code
   * org.triplea.ai.sidecar.exec}) and therefore cannot invoke {@link #purchase} directly.
   *
   * <p>Politics simulation runs with the default {@code simulatePoliticsInPurchase=true}, so the
   * purchase simulation may declare additional wars on {@code dataCopy} and populate {@link
   * #storedPoliticalActions}. {@code PurchaseExecutor} reads {@link #getStoredPoliticalActions()}
   * after this method returns to project them onto the {@code PurchasePlan} wire response, then
   * calls {@link #clearStoredPoliticalActions()} to prevent replay on the next turn.
   */
  public void invokePurchaseForSidecar(
      final boolean purchaseForBid,
      final int pusToSpend,
      final IPurchaseDelegate purchaseDelegate,
      final GameData data,
      final GamePlayer player) {
    purchase(purchaseForBid, pusToSpend, purchaseDelegate, data, player);
  }

  /**
   * Public bridge to the {@code protected} {@link #move} entry point for the AI sidecar's
   * combat-move phase.
   *
   * <p>The sidecar's {@code CombatMoveExecutor} lives in a separate package and therefore cannot
   * invoke {@link #move} directly. This method is a thin delegation with no additional behaviour —
   * keep it that way. All combat-move logic belongs in {@link #move}.
   *
   * <p>When {@code storedCombatMoveMap} has been restored from a {@link
   * games.strategy.triplea.ai.pro.data.ProSessionSnapshot} before this call, {@link #move} routes
   * to {@code ProCombatMoveAi#doMove(storedCombatMoveMap, delegate, data, player)} and clears the
   * stored map — exactly the same path taken in a normal in-process turn.
   */
  public void invokeCombatMoveForSidecar(
      final IMoveDelegate delegate, final GameData data, final GamePlayer player) {
    move(/* nonCombat= */ false, delegate, data, player);
  }

  /**
   * Sidecar-only bridge: run politics planning against the live PoliticsDelegate. Mirrors {@link
   * #invokeCombatMoveForSidecar} — kept thin so the sidecar boundary stays the only TripleA-side
   * change for politics support.
   *
   * <p>Note: this mutates the in-memory RelationshipTracker via the real delegate's attemptAction
   * calls. The sidecar rebuilds GameData from wire each turn, so this within-turn drift is
   * intentional — combat-move planning that follows must see the post-politics graph for declared
   * wars to result in actual attacks.
   *
   * <p>Callers must invoke {@link #reinitializeProDataForSidecar()} immediately before this method
   * so {@code proData.getData()} points at the session's live {@link GameData} (and thus the
   * installed {@code ObservingPoliticsDelegate}) rather than a stale purchase simulation copy.
   */
  public void invokePoliticsForSidecar() {
    politicsAi.politicalActions();
  }

  /**
   * Sidecar-only bridge: re-bind {@link ProData} to the live session {@link GameData} before
   * politics runs. The purchase phase leaves {@code proData} pointing at its simulation copy
   * ({@code dataCopy}) via the last {@code proData.initializeSimulation} call; without
   * re-initializing here, {@code proData.getData()} inside {@link ProPoliticsAi#politicalActions}
   * resolves to {@code dataCopy} instead of the session {@link GameData}, so the politics delegate
   * lookup misses the installed {@code ObservingPoliticsDelegate} and {@code
   * attemptsLeftThisTurn=0} (already consumed during the purchase simulation) silently filters out
   * every valid war action. Call this immediately before {@link #invokePoliticsForSidecar()} from
   * the sidecar's PoliticsExecutor.
   */
  public void reinitializeProDataForSidecar() {
    initializeData();
  }

  /**
   * Public bridge to the {@code protected} {@link #move} entry point for the AI sidecar's
   * noncombat-move phase.
   *
   * <p>Calls {@code move(true, ...)} which dispatches to {@code
   * ProNonCombatMoveAi.doNonCombatMove(storedFactoryMoveMap, storedPurchaseTerritories, delegate)}.
   * After the call {@code storedFactoryMoveMap} is cleared; {@code storedPurchaseTerritories} is
   * intentionally preserved for the subsequent place phase.
   */
  public void invokeNonCombatMoveForSidecar(
      final IMoveDelegate delegate, final GameData data, final GamePlayer player) {
    move(/* nonCombat= */ true, delegate, data, player);
  }

  /**
   * Projects the three stored ProAi maps into a {@link ProSessionSnapshot} for persistence across
   * HTTP request boundaries.
   *
   * <p>Called by the sidecar's {@code PurchaseExecutor} immediately after {@link
   * #invokePurchaseForSidecar} returns. Unit references are encoded as UUID strings; territory
   * references are encoded as territory names. The {@code unitIdMap} parameter is the sidecar's
   * wire-ID → UUID mapping at purchase time; it is stored in the snapshot so that subsequent
   * executors can pre-populate the session's live {@code unitIdMap} before {@code
   * WireStateApplier.apply()} runs, ensuring UUID references in the snapshot remain resolvable
   * after a process restart.
   *
   * <p>Null stored maps are projected as empty maps in the snapshot.
   *
   * @param wireToUuid the sidecar's wire-unit-ID → UUID mapping at snapshot time (Map Room unit IDs
   *     → serialised Java {@link UUID} strings)
   */
  public ProSessionSnapshot snapshotForSidecar(final Map<String, String> wireToUuid) {
    final Map<String, ProTerritorySnapshot> combatSnap = projectTerritoryMap(storedCombatMoveMap);
    final Map<String, ProTerritorySnapshot> factorySnap = projectTerritoryMap(storedFactoryMoveMap);
    final Map<String, PurchaseTerritorySnapshot> purchaseSnap =
        projectPurchaseMap(storedPurchaseTerritories);
    return new ProSessionSnapshot(combatSnap, factorySnap, purchaseSnap, wireToUuid);
  }

  private static Map<String, ProTerritorySnapshot> projectTerritoryMap(
      final Map<Territory, ProTerritory> src) {
    if (src == null) {
      return new HashMap<>();
    }
    final Map<String, ProTerritorySnapshot> out = new HashMap<>();
    for (final Map.Entry<Territory, ProTerritory> e : src.entrySet()) {
      out.put(e.getKey().getName(), projectTerritory(e.getValue()));
    }
    return out;
  }

  private static ProTerritorySnapshot projectTerritory(final ProTerritory pt) {
    final List<String> unitIds = new ArrayList<>();
    for (final Unit u : pt.getUnits()) {
      unitIds.add(u.getId().toString());
    }
    final List<String> bomberIds = new ArrayList<>();
    for (final Unit u : pt.getBombers()) {
      bomberIds.add(u.getId().toString());
    }
    final Map<String, List<String>> amphibSnap = new HashMap<>();
    for (final Map.Entry<Unit, List<Unit>> e : pt.getAmphibAttackMap().entrySet()) {
      final List<String> carried = new ArrayList<>();
      for (final Unit u : e.getValue()) {
        carried.add(u.getId().toString());
      }
      amphibSnap.put(e.getKey().getId().toString(), carried);
    }
    final Map<String, String> transportTerritorySnap = new HashMap<>();
    for (final Map.Entry<Unit, Territory> e : pt.getTransportTerritoryMap().entrySet()) {
      transportTerritorySnap.put(e.getKey().getId().toString(), e.getValue().getName());
    }
    final Map<String, String> bombardSnap = new HashMap<>();
    for (final Map.Entry<Unit, Territory> e : pt.getBombardTerritoryMap().entrySet()) {
      bombardSnap.put(e.getKey().getId().toString(), e.getValue().getName());
    }
    return new ProTerritorySnapshot(
        unitIds, bomberIds, amphibSnap, transportTerritorySnap, bombardSnap);
  }

  private static Map<String, PurchaseTerritorySnapshot> projectPurchaseMap(
      final Map<Territory, ProPurchaseTerritory> src) {
    if (src == null) {
      return new HashMap<>();
    }
    final Map<String, PurchaseTerritorySnapshot> out = new HashMap<>();
    for (final Map.Entry<Territory, ProPurchaseTerritory> e : src.entrySet()) {
      final List<PlaceTerritorySnapshot> places = new ArrayList<>();
      for (final ProPlaceTerritory ppt : e.getValue().getCanPlaceTerritories()) {
        final List<String> typeNames = new ArrayList<>();
        for (final Unit u : ppt.getPlaceUnits()) {
          typeNames.add(u.getType().getName());
        }
        places.add(new PlaceTerritorySnapshot(ppt.getTerritory().getName(), typeNames));
      }
      out.put(e.getKey().getName(), new PurchaseTerritorySnapshot(places));
    }
    return out;
  }

  /**
   * Restores {@code storedCombatMoveMap} from a snapshot. No-op if the map is already populated
   * (purchase ran in the same JVM request). Call this before dispatching a {@code combat-move}
   * decision; do NOT combine with the other restore methods — each phase clears its own map, and a
   * unified restore would re-populate stale entries for already-consumed phases.
   *
   * <p><b>Dead-unit resilience:</b> transport UUIDs absent from {@code data.getUnits()} (e.g.
   * transport sunk mid-turn) are dropped silently rather than throwing.
   */
  public void restoreCombatMoveMapFromSnapshot(final ProSessionSnapshot snap, final GameData data) {
    if (storedCombatMoveMap == null && !snap.combatMoveMap().isEmpty()) {
      storedCombatMoveMap = restoreTerritoryMap(snap.combatMoveMap(), data);
    }
  }

  /**
   * Restores {@code storedFactoryMoveMap} from a snapshot. No-op if already populated. Call this
   * before dispatching a {@code noncombat-move} decision; do NOT combine with the other restore
   * methods.
   *
   * <p>An empty {@code snap.factoryMoveMap()} is treated as "purchase ran but found no factory
   * territories" (a valid state) and restores {@code storedFactoryMoveMap} to an empty map. This is
   * distinct from a missing snapshot file (purchase never ran), which the caller handles by not
   * calling this method at all. Without this distinction the NCM executor crashes with
   * "storedFactoryMoveMap is null" when British (or any nation) has no factory territories in the
   * purchase-simulation phase — map-room#2191.
   */
  public void restoreFactoryMoveMapFromSnapshot(
      final ProSessionSnapshot snap, final GameData data) {
    if (storedFactoryMoveMap == null) {
      storedFactoryMoveMap =
          snap.factoryMoveMap().isEmpty()
              ? new HashMap<>()
              : restoreTerritoryMap(snap.factoryMoveMap(), data);
    }
  }

  /**
   * Restores {@code storedPurchaseTerritories} from a snapshot. No-op if already populated. Call
   * this before dispatching a {@code place} decision; do NOT combine with the other restore
   * methods.
   */
  public void restorePurchaseTerritoriesFromSnapshot(
      final ProSessionSnapshot snap, final GameData data) {
    if (storedPurchaseTerritories == null && !snap.purchaseTerritories().isEmpty()) {
      storedPurchaseTerritories = restorePurchaseMap(snap.purchaseTerritories(), data);
    }
  }

  /**
   * Returns {@code true} if {@code storedCombatMoveMap} has not been populated yet (either by a
   * purchase-phase think or by {@link #restoreCombatMoveMapFromSnapshot}). Used by {@code
   * CombatMoveExecutor} as a belt-and-suspenders guard before dispatching.
   */
  public boolean storedCombatMoveMapIsNull() {
    return storedCombatMoveMap == null;
  }

  /**
   * Returns {@code true} if {@code storedFactoryMoveMap} has not been populated yet. Used by {@code
   * NoncombatMoveExecutor} as a belt-and-suspenders guard before dispatching.
   */
  public boolean storedFactoryMoveMapIsNull() {
    return storedFactoryMoveMap == null;
  }

  /**
   * Returns {@code true} if {@code storedPurchaseTerritories} has not been populated yet. Used by
   * {@code NoncombatMoveExecutor} and {@code PlaceExecutor} as a guard before dispatching.
   */
  public boolean storedPurchaseTerritoriesIsNull() {
    return storedPurchaseTerritories == null;
  }

  /**
   * Returns the per-territory purchase plan built during the last {@link #invokePurchaseForSidecar}
   * call. Keys are factory territories (where production is rooted); each {@link
   * ProPurchaseTerritory} carries a list of {@link
   * games.strategy.triplea.ai.pro.data.ProPlaceTerritory} entries naming the actual placement
   * target and the units to place there. Consumed by the sidecar's {@code PurchaseExecutor} to emit
   * {@code PurchaseOrder(unitType, count, placeTerritory)} tuples with the real territory rather
   * than {@code null}.
   *
   * <p>Returns {@code null} if no purchase has run yet in this session.
   */
  public Map<Territory, ProPurchaseTerritory> getStoredPurchaseTerritories() {
    return storedPurchaseTerritories;
  }

  private static Map<Territory, ProTerritory> restoreTerritoryMap(
      final Map<String, ProTerritorySnapshot> snap, final GameData data) {
    final Map<Territory, ProTerritory> out = new HashMap<>();
    for (final Map.Entry<String, ProTerritorySnapshot> e : snap.entrySet()) {
      final Territory t = data.getMap().getTerritoryOrNull(e.getKey());
      if (t == null) {
        continue;
      }
      final ProTerritory pt = new ProTerritory(t, null);
      final ProTerritorySnapshot s = e.getValue();
      for (final String uid : s.unitIds()) {
        final Unit u = data.getUnits().get(UUID.fromString(uid));
        if (u != null) {
          pt.addUnit(u);
        }
      }
      for (final String uid : s.bomberIds()) {
        final Unit u = data.getUnits().get(UUID.fromString(uid));
        if (u != null) {
          pt.getBombers().add(u);
        }
      }
      for (final Map.Entry<String, List<String>> ae : s.amphibAttackMap().entrySet()) {
        final Unit transport = data.getUnits().get(UUID.fromString(ae.getKey()));
        if (transport == null) {
          // dead transport — drop silently (see ProMoveUtils.calculateAmphibRoutes NPE risk)
          continue;
        }
        final List<Unit> carried = new ArrayList<>();
        for (final String uid : ae.getValue()) {
          final Unit u = data.getUnits().get(UUID.fromString(uid));
          if (u != null) {
            carried.add(u);
          }
        }
        pt.getAmphibAttackMap().put(transport, carried);
        if (s.transportTerritoryMap().containsKey(ae.getKey())) {
          final Territory origin =
              data.getMap().getTerritoryOrNull(s.transportTerritoryMap().get(ae.getKey()));
          if (origin != null) {
            pt.getTransportTerritoryMap().put(transport, origin);
          }
        }
      }
      for (final Map.Entry<String, String> be : s.bombardTerritoryMap().entrySet()) {
        final Unit u = data.getUnits().get(UUID.fromString(be.getKey()));
        final Territory target = data.getMap().getTerritoryOrNull(be.getValue());
        if (u != null && target != null) {
          pt.getBombardTerritoryMap().put(u, target);
        }
      }
      out.put(t, pt);
    }
    return out;
  }

  private static Map<Territory, ProPurchaseTerritory> restorePurchaseMap(
      final Map<String, PurchaseTerritorySnapshot> snap, final GameData data) {
    final Map<Territory, ProPurchaseTerritory> out = new HashMap<>();
    for (final Map.Entry<String, PurchaseTerritorySnapshot> e : snap.entrySet()) {
      final Territory prodTerritory = data.getMap().getTerritoryOrNull(e.getKey());
      if (prodTerritory == null) {
        continue;
      }
      // Reconstruct a minimal ProPurchaseTerritory. unitProduction=0 is intentional: the
      // only field ProPurchaseAi.place() reads is canPlaceTerritories — unitProduction is
      // only accessed by getRemainingUnitProduction(), which is called on a fresh
      // placeNonConstructionTerritories list, not on the stored one.
      final ProPurchaseTerritory ppt =
          new ProPurchaseTerritory(prodTerritory, data, data.getPlayerList().getNullPlayer(), 0);
      // Clear the auto-populated canPlaceTerritories (constructed from the live map) and
      // replace with the snapshotted list, which carries the placeUnits from purchase.
      ppt.getCanPlaceTerritories().clear();
      for (final PlaceTerritorySnapshot pts : e.getValue().canPlaceTerritories()) {
        final Territory placeT = data.getMap().getTerritoryOrNull(pts.territoryName());
        if (placeT == null) {
          continue;
        }
        final ProPlaceTerritory placeTerritory = new ProPlaceTerritory(placeT);
        for (final String typeName : pts.placeUnitTypes()) {
          final Optional<games.strategy.engine.data.UnitType> maybeType =
              data.getUnitTypeList().getUnitType(typeName);
          if (maybeType.isEmpty()) {
            continue;
          }
          // Create a temp scratch unit of the right type. Using createTemp (isTemp=true) so the
          // scratch unit is NOT registered in GameData.getUnits(), avoiding pollution of the live
          // unit list. Owner is not consulted by ProPurchaseAi.place() — only getType().equals()
          // is used for matching.
          final Unit scratch =
              maybeType.get().createTemp(1, data.getPlayerList().getNullPlayer()).get(0);
          placeTerritory.getPlaceUnits().add(scratch);
        }
        ppt.getCanPlaceTerritories().add(placeTerritory);
      }
      out.put(prodTerritory, ppt);
    }
    return out;
  }

  /** The planes of {@code player} in {@code data}, each with where it is in {@code simulated}. */
  private static Map<Unit, Territory> findPlanes(
      final GameData simulated, final GameData data, final GamePlayer player) {
    final Map<Unit, Territory> planes = new LinkedHashMap<>();
    for (final Territory t : simulated.getMap().getTerritories()) {
      for (final Unit u : t.getMatches(Matches.unitIsAir().and(Matches.unitIsOwnedBy(player)))) {
        final Unit plane = data.getUnits().get(u.getId());
        // A simulated battle can turn a damaged plane into a new unit
        if (plane != null) {
          planes.put(plane, data.getMap().getTerritoryOrNull(t.getName()));
        }
      }
    }
    return planes;
  }

  @Nullable
  GameData copyData(GameData data) {
    GameDataManager.Options options = GameDataManager.Options.builder().withDelegates(true).build();
    GameData dataCopy = GameDataUtils.cloneGameData(data, options).orElse(null);
    Optional.ofNullable(dataCopy).ifPresent(this::prepareData);
    return dataCopy;
  }

  private static List<GameStep> getGameStepsForPlayer(
      GameData gameData, GamePlayer gamePlayer, int startStep) {
    int stepIndex = 0;
    final List<GameStep> gameSteps = new ArrayList<>();
    for (final GameStep gameStep : gameData.getSequence()) {
      if (stepIndex >= startStep && gamePlayer.equals(gameStep.getPlayerId())) {
        gameSteps.add(gameStep);
      }
      stepIndex++;
    }
    return gameSteps;
  }

  private boolean hasNonCombatMove(Collection<GameStep> steps) {
    return steps.stream().anyMatch(s -> GameStep.isNonCombatMoveStepName(s.getName()));
  }

  @Override
  protected void place(
      final boolean bid,
      final IAbstractPlaceDelegate placeDelegate,
      final GameState data,
      final GamePlayer player) {
    final long start = System.currentTimeMillis();
    ProLogUi.notifyStartOfRound(data, player);
    initializeData();
    purchaseAi.place(storedPurchaseTerritories, placeDelegate);
    storedPurchaseTerritories = null;
    ProLogger.info(player.getName() + " time for place=" + (System.currentTimeMillis() - start));
  }

  @Override
  protected void tech(
      final ITechDelegate techDelegate, final GameData data, final GamePlayer player) {
    ProTechAi.tech(techDelegate, data, player, proData);
  }

  public Optional<Territory> retreatQuery(
      final UUID battleId,
      final boolean submerge,
      final Territory battleTerritory,
      final Collection<Territory> possibleTerritories,
      final String message) {
    initializeData();

    // Get battle data
    final GameData data = getGameData();
    final GamePlayer player = this.getGamePlayer();
    final BattleDelegate delegate = data.getBattleDelegate();
    final IBattle battle = delegate.getBattleTracker().getPendingBattle(battleId);

    if (battle == null || battleTerritory == null) {
      return Optional.empty();
    }
    // ProRetreatAi assumes every attacker leaves. Units that landed from the sea never do, and
    // overland units only with partial amphibious retreat. Paratroopers need an overland way out.
    // shortcut: paratroopers count as staying even with a way out, check it once that case matters.
    final Predicate<Unit> staysBehind =
        Properties.getPartialAmphibiousRetreat(data.getProperties())
            ? Matches.unitWasAmphibious().or(Matches.unitIsParatrooper())
            : Matches.unitIsLand();
    if (battle.isAmphibious()
        && (!proData.isBeta() || battle.getAttackingUnits().stream().anyMatch(staysBehind))) {
      return Optional.empty();
    }

    // If attacker with more unit strength or strafing and isn't land battle with only air left then
    // don't retreat
    final boolean isAttacker = player.equals(battle.getAttacker());
    final Collection<Unit> attackers = battle.getAttackingUnits();
    final Collection<Unit> defenders = battle.getDefendingUnits();
    final double strengthDifference =
        ProBattleUtils.estimateStrengthDifference(battleTerritory, attackers, defenders);
    final boolean isStrafing = isAttacker && storedStrafingTerritories.contains(battleTerritory);
    final Integer strafeRounds = storedStrafeRetreats.get(battleTerritory.getName());
    if (isAttacker
        && !submerge
        && strafeRounds != null
        && battle.getBattleRound() >= strafeRounds
        && !possibleTerritories.isEmpty()
        && proData.isBeta()) {
      final Territory to = ProBattleUtils.strafeRetreatTerritory(possibleTerritories, player);
      ProLogger.info(
          player.getName()
              + " strafing: retreating from "
              + battleTerritory
              + " after round "
              + battle.getBattleRound()
              + " to "
              + to);
      return Optional.of(to);
    }
    ProLogger.info(
        player.getName()
            + " checking retreat from territory "
            + battleTerritory
            + ", attackers="
            + attackers.size()
            + ", defenders="
            + defenders.size()
            + ", submerge="
            + submerge
            + ", attacker="
            + isAttacker
            + ", isStrafing="
            + isStrafing);
    if ((isStrafing || (isAttacker && strengthDifference > 50))
        && (battleTerritory.isWater() || attackers.stream().anyMatch(Matches.unitIsLand()))) {
      return Optional.empty();
    }
    prepareData(getGameData());
    return retreatAi.retreatQuery(battleId, battleTerritory, possibleTerritories);
  }

  @Override
  public boolean shouldBomberBomb(final Territory territory) {
    return combatMoveAi.isBombing();
  }

  @Override
  public Territory selectTerritoryForAirToLand(
      final Collection<Territory> candidates,
      final Territory currentTerritory,
      final String unitMessage) {
    initializeData();
    prepareData(getGameData());
    final GamePlayer player = getGamePlayer();
    final ProTerritoryManager territoryManager = new ProTerritoryManager(calc, proData);
    territoryManager.populateEnemyAttackOptions(List.of(), candidates);
    // The query does not name the landing units, so the air in the current territory stands in.
    final Collection<Unit> landingAir =
        currentTerritory.getMatches(Matches.unitIsOwnedBy(player).and(Matches.unitIsAir()));
    return chooseAirLanding(
        candidates,
        t -> assessLanding(t, landingAir, territoryManager.getEnemyAttackOptions().getMax(t)));
  }

  /** What an air landing at one candidate faces; loss chances are the enemy's win percentage. */
  record LandingAssessment(
      double lossChanceWithout, double lossChanceWith, double groundStrength) {}

  private LandingAssessment assessLanding(
      final Territory t, final Collection<Unit> landingAir, @Nullable final ProTerritory enemy) {
    final GamePlayer player = getGamePlayer();
    final Collection<Unit> defenders = t.getMatches(Matches.isUnitAllied(player));
    final double groundStrength =
        ProBattleUtils.estimateStrength(
            t,
            CollectionUtils.getMatches(defenders, Matches.unitIsAir().negate()),
            new ArrayList<>(),
            false);
    if (enemy == null) {
      return new LandingAssessment(0, 0, groundStrength);
    }
    final Set<Unit> attackers = new HashSet<>(enemy.getMaxUnits());
    attackers.addAll(enemy.getMaxAmphibUnits());
    final Set<Unit> bombarding = enemy.getMaxBombardUnits();
    // The landing air may already be in the candidate (eg: the current territory).
    final Set<Unit> defendersWithAir = new HashSet<>(defenders);
    defendersWithAir.addAll(landingAir);
    return new LandingAssessment(
        calc.calculateBattleResults(proData, t, attackers, defenders, bombarding)
            .getWinPercentage(),
        calc.calculateBattleResults(proData, t, attackers, defendersWithAir, bombarding)
            .getWinPercentage(),
        groundStrength);
  }

  /**
   * Picks where air should land: a territory the air is the deciding factor in holding, otherwise
   * the one least likely to be lost to an attack next turn, then the one with the most allied
   * ground. Remaining ties go to the first candidate in iteration order.
   */
  static Territory chooseAirLanding(
      final Collection<Territory> candidates, final Function<Territory, LandingAssessment> assess) {
    final Map<Territory, LandingAssessment> assessments = new LinkedHashMap<>();
    candidates.forEach(t -> assessments.put(t, assess.apply(t)));
    final Comparator<Territory> safest =
        Comparator.comparingDouble((Territory t) -> assessments.get(t).lossChanceWith())
            .thenComparing(t -> -assessments.get(t).groundStrength());
    return assessments.keySet().stream()
        .filter(t -> assessments.get(t).lossChanceWithout() >= AIR_DECIDES_THRESHOLD)
        .filter(t -> assessments.get(t).lossChanceWith() < AIR_DECIDES_THRESHOLD)
        .min(safest)
        .or(() -> assessments.keySet().stream().min(safest))
        .orElse(null);
  }

  @Override
  public Collection<Unit> selectUnitsQuery(
      final Territory current, final Collection<Unit> possible, final String message) {
    if (!proData.isBeta()) {
      return super.selectUnitsQuery(current, possible, message);
    }
    // Only asked which defending air units launch to intercept; null launches none and, when
    // defenders may withdraw, also keeps them out of the battle that follows.
    final int maxInterceptors = AirBattle.getMaxInterceptionCount(current, possible);
    return possible.stream()
        .sorted(
            Comparator.comparingInt((Unit u) -> u.getUnitAttachment().getAirDefense(u.getOwner()))
                .reversed())
        .limit(maxInterceptors)
        .collect(Collectors.toList());
  }

  // TODO: Consider supporting this functionality
  @Override
  public Collection<Unit> getNumberOfFightersToMoveToNewCarrier(
      final Collection<Unit> fightersThatCanBeMoved, final Territory from) {
    return new ArrayList<>();
  }

  @Override
  public CasualtyDetails selectCasualties(
      final Collection<Unit> selectFrom,
      final Map<Unit, Collection<Unit>> dependents,
      final int count,
      final String message,
      final DiceRoll dice,
      final GamePlayer hit,
      final Collection<Unit> friendlyUnits,
      final Collection<Unit> enemyUnits,
      final boolean amphibious,
      final Collection<Unit> amphibiousLandAttackers,
      final CasualtyList defaultCasualties,
      final UUID battleId,
      final Territory battleSite,
      final boolean allowMultipleHitsPerUnit) {
    initializeData();

    if (defaultCasualties.size() != count) {
      throw new IllegalStateException(
          String.format(
              "Select Casualties showing different numbers for number of hits to take (%s) vs "
                  + "total size of default casualty selections (%s) in %s (hit = %s)",
              count, defaultCasualties.size(), battleSite, hit.getName()));
    }
    if (defaultCasualties.getKilled().isEmpty()) {
      return new CasualtyDetails(defaultCasualties, false);
    }

    // Consider unit cost
    final CasualtyDetails myCasualties = new CasualtyDetails(false);
    myCasualties.addToDamaged(defaultCasualties.getDamaged());
    final List<Unit> selectFromSorted = new ArrayList<>(selectFrom);
    if (enemyUnits.isEmpty()) {
      selectFromSorted.sort(ProPurchaseUtils.getCostComparator(proData));
    } else {

      // Get battle data
      final GameData data = getGameData();
      final GamePlayer player = this.getGamePlayer();
      final BattleDelegate delegate = data.getBattleDelegate();
      final IBattle battle = delegate.getBattleTracker().getPendingBattle(battleId);

      // AA fire during movement has no associated pending battle; fall back to
      // simple cost-based sorting since no attacker/defender context is available.
      if (battle == null) {
        selectFromSorted.sort(ProPurchaseUtils.getCostComparator(proData));
      } else {
        // If defender and could lose battle then don't consider unit cost as just trying to survive
        boolean needToCheck = true;
        final boolean isAttacker = player.equals(battle.getAttacker());
        if (!isAttacker) {
          final Collection<Unit> attackers = battle.getAttackingUnits();
          final Collection<Unit> defenders = new ArrayList<>(battle.getDefendingUnits());
          defenders.removeAll(defaultCasualties.getKilled());
          final double strengthDifference =
              ProBattleUtils.estimateStrengthDifference(battleSite, attackers, defenders);
          int minStrengthDifference = 60;
          if (!Properties.getLowLuck(data.getProperties())) {
            minStrengthDifference = 55;
          }
          if (strengthDifference > minStrengthDifference) {
            needToCheck = false;
          }
        }

        if (needToCheck) {
          ProCasualtyUtils.moveDearUnitsBack(selectFromSorted, proData);
        }
      }
    }

    // Interleave carriers and planes
    final List<Unit> interleavedTargetList =
        new ArrayList<>(ProTransportUtils.interleaveUnitsCarriersAndPlanes(selectFromSorted, 0));
    final List<Unit> killed =
        keepLandToCapture(
            new ArrayList<>(interleavedTargetList.subList(0, defaultCasualties.getKilled().size())),
            selectFrom,
            defaultCasualties.getDamaged(),
            hit,
            friendlyUnits,
            enemyUnits,
            battleId,
            battleSite);
    killed.forEach(myCasualties::addToKilled);
    if (count != myCasualties.size()) {
      throw new IllegalStateException("AI chose wrong number of casualties");
    }
    return myCasualties;
  }

  private void rememberCanHold(final Map<Territory, ProTerritory> plan) {
    final Map<String, Boolean> canHold = new HashMap<>();
    plan.forEach((t, patd) -> canHold.put(t.getName(), patd.isCanHold()));
    plannedCanHold = canHold;
  }

  /**
   * When attacking land (not strafing) and {@code killed} would take the last land unit while air
   * survives, loses the cheapest surviving air unit instead, since only land units capture. Skips
   * the swap when the capture is worth less than the extra casualty cost, or when the attack with
   * the land unit kept wins under 50%.
   */
  private List<Unit> keepLandToCapture(
      final List<Unit> killed,
      final Collection<Unit> selectFrom,
      final Collection<Unit> damaged,
      final GamePlayer hit,
      final Collection<Unit> friendlyUnits,
      final Collection<Unit> enemyUnits,
      final UUID battleId,
      final Territory battleSite) {
    final GamePlayer player = getGamePlayer();
    if (battleSite.isWater()
        || !player.equals(hit)
        || storedStrafingTerritories.contains(battleSite)
        || storedStrafeRetreats.containsKey(battleSite.getName())) {
      return killed;
    }
    final IBattle battle =
        getGameData().getBattleDelegate().getBattleTracker().getPendingBattle(battleId);
    final Collection<Unit> attackersAlive;
    final Collection<Unit> defendersLeft;
    if (battle != null) {
      if (!player.equals(battle.getAttacker())) {
        return killed;
      }
      attackersAlive = battle.getAttackingUnits();
      defendersLeft = battle.getDefendingUnits();
    } else {
      // No pending battle (AA fire in a move, or a direct call): attacking if the land is enemy.
      if (!Matches.isTerritoryEnemy(player).test(battleSite)) {
        return killed;
      }
      attackersAlive = friendlyUnits;
      defendersLeft = enemyUnits;
    }
    final Optional<ProCasualtyUtils.KeepLandSwap> swap =
        ProCasualtyUtils.findKeepLandSwap(
            killed, attackersAlive, selectFrom, damaged, u -> ProPurchaseUtils.getCost(proData, u));
    if (swap.isEmpty()) {
      return killed;
    }
    final double captureValue =
        ProCasualtyUtils.captureValue(
            battleSite,
            player,
            plannedCanHold.getOrDefault(battleSite.getName(), false),
            getGameData());
    final double extraCost =
        ProPurchaseUtils.getCost(proData, swap.get().airToLose())
            - ProPurchaseUtils.getCost(proData, swap.get().landToKeep());
    if (captureValue <= extraCost) {
      return killed;
    }
    final List<Unit> withLand = new ArrayList<>(attackersAlive);
    withLand.removeAll(swap.get().apply(killed));
    final Collection<Unit> defenders =
        CollectionUtils.getMatches(defendersLeft, Matches.unitIsNotInfrastructure());
    prepareData(getGameData());
    final double keepLandWin =
        defenders.isEmpty()
            ? 100
            : calc.calculateBattleResultsNoSubmerge(
                    proData, battleSite, withLand, defenders, new HashSet<>())
                .getWinPercentage();
    ProLogger.debug(
        player.getName()
            + " keep-land check at "
            + battleSite.getName()
            + ": keep "
            + swap.get().landToKeep().getType().getName()
            + ", lose "
            + swap.get().airToLose().getType().getName()
            + ", capture value="
            + captureValue
            + ", extra cost="
            + extraCost
            + ", win% with land kept="
            + keepLandWin);
    // NaN if the calculator has no data.
    if (Double.isNaN(keepLandWin) || keepLandWin < 50) {
      return killed;
    }
    return swap.get().apply(killed);
  }

  @Override
  public Map<Territory, Collection<Unit>> scrambleUnitsQuery(
      final Territory scrambleTo,
      final Map<Territory, Tuple<Collection<Unit>, Collection<Unit>>> possibleScramblers) {
    initializeData();
    ProLogger.info(
        getGamePlayer().getName()
            + " checking scramble to "
            + scrambleTo
            + ", possibleScramblers="
            + possibleScramblers);
    prepareData(getGameData());
    return scrambleAi.scrambleUnitsQuery(scrambleTo, possibleScramblers);
  }

  @Override
  public boolean selectAttackSubs(final Territory unitTerritory) {
    initializeData();

    // Get battle data
    final GameData data = getGameData();
    final GamePlayer player = this.getGamePlayer();
    final BattleDelegate delegate = data.getBattleDelegate();
    final IBattle battle =
        delegate.getBattleTracker().getPendingBattle(unitTerritory, BattleType.NORMAL);

    // If battle is null then don't attack
    if (battle == null) {
      return false;
    }
    final Collection<Unit> attackers = battle.getAttackingUnits();
    final Collection<Unit> defenders = battle.getDefendingUnits();
    ProLogger.info(
        player.getName()
            + " checking sub attack in "
            + unitTerritory
            + ", attackers="
            + attackers
            + ", defenders="
            + defenders);
    prepareData(getGameData());

    // Calculate battle results
    final ProBattleResult result =
        calc.calculateBattleResults(proData, unitTerritory, attackers, defenders, new HashSet<>());
    ProLogger.debug(player.getName() + " sub attack TUVSwing=" + result.getTuvSwing());
    return result.getTuvSwing() > 0;
  }

  @Override
  public void politicalActions() {
    initializeData();

    if (storedPoliticalActions == null) {
      politicsAi.politicalActions();
    } else {
      politicsAi.doActions(storedPoliticalActions);
      storedPoliticalActions = null;
    }
  }
}
