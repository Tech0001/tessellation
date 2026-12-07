package io.constellationnetwork.node.shared.infrastructure.consensus

import scala.concurrent.duration._

import io.constellationnetwork.node.shared.infrastructure.consensus.declaration.Facility
import io.constellationnetwork.node.shared.infrastructure.consensus.state.Candidates
import io.constellationnetwork.schema.SnapshotOrdinal
import io.constellationnetwork.security.hash.Hash

import weaver.SimpleIOSuite

object FreshV35EndTimeSuite extends SimpleIOSuite {
  private def select(candidate: Option[Long], parent: Option[Long] = Some(1000L), view: Long = 0L) =
    ConsensusEndTime.selectFreshV35(candidate, parent, view, 1.second, Some(1.second))

  private def facilities(clocks: Option[Long]*) =
    clocks.map(clock =>
      Facility(
        eventHashes = Set.empty[Hash],
        candidates = Candidates(Set.empty),
        trigger = None,
        facilitatorsHash = Hash.empty,
        lastGlobalSnapshotOrdinal = SnapshotOrdinal.MinValue,
        lastSnapshotHash = Hash.empty,
        proposerClockMs = clock
      )
    )

  pureTest("cold-parent Facility median is invalid before selection and valid after selection") {
    val parent = Some(1791512724466L)
    val accepted = facilities(Some(1792109742999L), Some(1792109743000L), Some(1792109743001L))
    val candidate = ConsensusEndTime.compute(accepted, parent)
    val result = ConsensusEndTime.selectFreshV35(candidate, parent, 0L, 1.minute, Some(5.minutes))
    expect.same(Some(1792109743000L), candidate) &&
    expect.same(
      Left("consensus_end_time_above_view_bound"),
      ConsensusEndTime.validateProposed(candidate, parent, 0L, 1.minute, Some(5.minutes))
    ) &&
    expect.same(Right(Some(1791513024466L)), result) &&
    expect(result.exists(t => ConsensusEndTime.validateProposed(t, parent, 0L, 1.minute, Some(5.minutes)).isRight)) &&
    expect.same(candidate, ConsensusEndTime.compute(accepted, parent))
  }

  pureTest("ordinary within-bound median and original Facilities are unchanged") {
    val accepted = facilities(Some(1100L), Some(1200L), Some(1300L))
    val before = accepted.toList
    val candidate = ConsensusEndTime.compute(accepted, Some(1000L))
    expect.same(Right(Some(1200L)), select(candidate)) && expect.same(before, accepted.toList)
  }

  pureTest("strict parent+1 lower endpoint is preserved") {
    val candidate = ConsensusEndTime.compute(facilities(Some(900L)), Some(1000L))
    expect.same(Some(1001L), candidate) && expect.same(Right(Some(1001L)), select(candidate))
  }

  pureTest("upper endpoint is unchanged; upper+1 saturates only the fresh candidate") {
    expect.same(Right(Some(2000L)), select(Some(2000L))) &&
    expect.same(Right(Some(2000L)), select(Some(2001L))) &&
    expect.same(
      Left("consensus_end_time_above_view_bound"),
      ConsensusEndTime.validateProposed(Some(2001L), Some(1000L), 0L, 1.second, Some(1.second))
    )
  }

  pureTest("committed view expands allowance without a clock-derived view jump") {
    expect.same(Right(Some(3000L)), select(Some(9000L), view = 1L)) &&
    expect.same(Right(Some(2000L)), select(Some(9000L), view = 0L)) &&
    expect.same(Right(Some(2000L)), select(Some(9000L), view = -1L))
  }

  pureTest("missing duration uses the unchanged deterministic view-interval fallback") {
    expect.same(Right(Some(1100L)), ConsensusEndTime.selectFreshV35(Some(9000L), Some(1000L), 0L, 100.millis, None))
  }

  pureTest("below-threshold and empty Facilities preserve None even at an exhausted parent") {
    val candidate = ConsensusEndTime.compute(facilities(Some(9000L), None, None), Some(1000L))
    expect.same(None, candidate) && expect.same(Right(None), select(candidate)) &&
    expect.same(Right(None), select(None, Some(Long.MaxValue))) &&
    expect.same(None, ConsensusEndTime.compute(List.empty[Facility], None))
  }

  pureTest("bootstrap parent None preserves the computed candidate") {
    val candidate = ConsensusEndTime.compute(facilities(Some(9000L)), None)
    expect.same(Right(Some(9000L)), select(candidate, None)) &&
    expect.same(Right(None), select(None, None))
  }

  pureTest("negative bootstrap candidate remains rejected by the unchanged validator") {
    expect.same(Left("consensus_end_time_negative"), select(Some(-1L), None))
  }

  pureTest("legacy compute remains uncapped and does not call the fresh-v35 selector") {
    val candidate = ConsensusEndTime.compute(facilities(Some(9000L)), Some(1000L))
    expect.same(Some(9000L), candidate) && expect.same(Right(Some(2000L)), select(candidate))
  }

  pureTest("exhausted Long parent rejects even if legacy compute overflowed parent+1") {
    val candidate = ConsensusEndTime.compute(facilities(Some(1L)), Some(Long.MaxValue))
    expect.same(Left("consensus_end_time_empty_proposal_interval"), select(candidate, Some(Long.MaxValue)))
  }

  pureTest("last representable parent+1 remains valid without wraparound") {
    expect.same(Right(Some(Long.MaxValue)), select(Some(Long.MaxValue), Some(Long.MaxValue - 1)))
  }

  pureTest("huge committed-view product uses BigInt and the validator's Long ceiling") {
    val selected = ConsensusEndTime.selectFreshV35(Some(Long.MaxValue), Some(1000L), Long.MaxValue, 1.day, Some(5.minutes))
    expect.same(Right(Some(Long.MaxValue)), selected) &&
    expect.same(Right(()), ConsensusEndTime.validateProposed(Some(Long.MaxValue), Some(1000L), Long.MaxValue, 1.day, Some(5.minutes)))
  }

  pureTest("zero or negative allowance rejects an impossible nonempty interval") {
    expect.same(
      Left("consensus_end_time_empty_proposal_interval"),
      ConsensusEndTime.selectFreshV35(Some(1001L), Some(1000L), 0L, 1.second, Some(Duration.Zero))
    ) &&
    expect.same(
      Left("consensus_end_time_empty_proposal_interval"),
      ConsensusEndTime.selectFreshV35(Some(1001L), Some(1000L), 0L, 1.second, Some(-1.millis))
    )
  }

  pureTest("Facility permutation and threshold behavior are retained") {
    val accepted = facilities(Some(9000L), Some(8000L), None)
    expect.same(select(ConsensusEndTime.compute(accepted, Some(1000L))), select(ConsensusEndTime.compute(accepted.reverse, Some(1000L)))) &&
    expect.same(Right(Some(2000L)), select(ConsensusEndTime.compute(accepted, Some(1000L))))
  }
}
