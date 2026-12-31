package games.strategy.triplea.ai.pro.data;

import games.strategy.engine.data.GamePlayer;
import games.strategy.engine.data.GameState;
import games.strategy.engine.data.Resource;
import games.strategy.engine.data.Territory;
import games.strategy.triplea.Constants;
import org.triplea.java.collections.IntegerMap;

/** Tracks available resources during an AI purchase analysis. */
public class ProResourceTracker {

  private final IntegerMap<Resource> resources;
  private IntegerMap<Resource> tempPurchases = new IntegerMap<>();

  public ProResourceTracker(final GamePlayer player) {
    resources = player.getResources().getResourcesCopy();
  }

  public ProResourceTracker(final int pus, final GameState data) {
    resources = new IntegerMap<>();
    resources.add(data.getResourceList().getResourceOrThrow(Constants.PUS), pus);
  }

  public boolean hasEnough(final ProPurchaseOption ppo) {
    return hasEnough(ppo.getCosts());
  }

  public boolean hasEnough(final IntegerMap<Resource> amount) {
    return getRemaining().greaterThanOrEqualTo(amount);
  }

  /**
   * Whether a unit bought for {@code a} is paid from the same pool as one placed in {@code b}. The
   * unified tracker has one pool, so always true; a split tracker compares the pools.
   */
  public boolean samePool(final Territory a, final Territory b) {
    return true;
  }

  /**
   * Territory-aware overload. Default implementation ignores the territory and delegates to the
   * unified {@link #hasEnough(ProPurchaseOption)}. Subclasses that split resources by territory
   * (see {@code ProSplitResourceTracker}) should override to route the check to the correct pool.
   */
  public boolean hasEnough(final ProPurchaseOption ppo, final Territory placeTerr) {
    return hasEnough(ppo);
  }

  /** Territory-aware overload; default delegates to {@link #purchase(ProPurchaseOption)}. */
  public void purchase(final ProPurchaseOption ppo, final Territory placeTerr) {
    purchase(ppo);
  }

  /** Territory-aware overload; default delegates to {@link #tempPurchase(ProPurchaseOption)}. */
  public void tempPurchase(final ProPurchaseOption ppo, final Territory placeTerr) {
    tempPurchase(ppo);
  }

  /**
   * Territory-aware overload; default delegates to {@link #removeTempPurchase(ProPurchaseOption)}.
   */
  public void removeTempPurchase(final ProPurchaseOption ppo, final Territory placeTerr) {
    removeTempPurchase(ppo);
  }

  /** Territory-aware overload; default delegates to {@link #removePurchase(ProPurchaseOption)}. */
  public void removePurchase(final ProPurchaseOption ppo, final Territory placeTerr) {
    removePurchase(ppo);
  }

  public void purchase(final ProPurchaseOption ppo) {
    resources.subtract(ppo.getCosts());
  }

  public void removePurchase(final ProPurchaseOption ppo) {
    if (ppo != null) {
      resources.add(ppo.getCosts());
    }
  }

  public void tempPurchase(final ProPurchaseOption ppo) {
    tempPurchases.add(ppo.getCosts());
  }

  public void removeTempPurchase(final ProPurchaseOption ppo) {
    if (ppo != null) {
      tempPurchases.subtract(ppo.getCosts());
    }
  }

  public void confirmTempPurchases() {
    resources.subtract(tempPurchases);
    clearTempPurchases();
  }

  public void clearTempPurchases() {
    tempPurchases = new IntegerMap<>();
  }

  public boolean isEmpty() {
    final IntegerMap<Resource> remaining = getRemaining();
    return !remaining.isEmpty() && remaining.allValuesEqual(0);
  }

  public int getRemainingPUs(final GameState data) {
    final Resource pus = data.getResourceList().getResourceOrThrow(Constants.PUS);
    return getRemaining().getInt(pus);
  }

  public int getTempPUs(final GameState data) {
    final Resource pus = data.getResourceList().getResourceOrThrow(Constants.PUS);
    return tempPurchases.getInt(pus);
  }

  @Override
  public String toString() {
    // Render as "Resource=N ..." — IntegerMap.toString() is multi-line and breaks structured log
    // lines when embedded verbatim. (#2576)
    final IntegerMap<Resource> remaining = getRemaining();
    final StringBuilder sb = new StringBuilder();
    for (final Resource r : remaining.keySet()) {
      if (sb.length() > 0) {
        sb.append(' ');
      }
      sb.append(r.getName()).append('=').append(remaining.getInt(r));
    }
    return sb.isEmpty() ? "empty" : sb.toString();
  }

  private IntegerMap<Resource> getRemaining() {
    final IntegerMap<Resource> combinedResources = new IntegerMap<>(resources);
    combinedResources.subtract(tempPurchases);
    return combinedResources;
  }
}
