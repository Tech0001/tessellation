package io.constellationnetwork.node.shared.infrastructure.consensus

import cats.data.NonEmptySet
import cats.effect.{IO, Resource}
import cats.syntax.all._

import scala.collection.immutable.{SortedMap, SortedSet}
import scala.concurrent.duration._

import io.constellationnetwork.json.JsonSerializer
import io.constellationnetwork.node.shared.infrastructure.consensus.CertifiedConsensus._
import io.constellationnetwork.node.shared.infrastructure.consensus.declaration.{Facility, Proposal}
import io.constellationnetwork.node.shared.infrastructure.consensus.state.Candidates
import io.constellationnetwork.node.shared.infrastructure.consensus.trigger.EventTrigger
import io.constellationnetwork.schema.SnapshotOrdinal
import io.constellationnetwork.schema.peer.PeerId
import io.constellationnetwork.security.hash.Hash
import io.constellationnetwork.security.key.ops._
import io.constellationnetwork.security.{Hasher, KeyPairGenerator, SecurityProvider}

import io.circe.syntax._
import weaver.MutableIOSuite

/** Exercises production Facility computation -> fresh selection -> proposalValue -> rederiveCertifiedValue -> validateValue. */
object FreshV35EndTimeCompositionSuite extends MutableIOSuite {
  type Res = (Hasher[IO], SecurityProvider[IO])

  override def sharedResource: Resource[IO, Res] =
    for {
      serializer <- Resource.eval(JsonSerializer.forAsync[IO])
      provider <- SecurityProvider.forAsync[IO]
      implicit0(json: JsonSerializer[IO]) = serializer
    } yield (Hasher.forJson[IO], provider)

  private val parent = Some(1791512724466L)
  private val upper = 1791513024466L
  private val parentHash = Hash("c22100452f862d1a574efbf286f943c1e36811df62f667570032580b6e4df00d")
  private val artifactHash = Hash.fromBytes("synthetic-artifact".getBytes("UTF-8"))
  private val context = "synthetic-context"

  private def computeCandidate(clock: Option[Long]): Option[Long] =
    ConsensusEndTime.compute(
      List(Facility(Set.empty, Candidates(Set.empty), None, Hash.empty, SnapshotOrdinal.MinValue, parentHash, proposerClockMs = clock)),
      parent
    )

  private def build(committee: NonEmptySet[PeerId], endTime: Option[Long])(implicit hasher: Hasher[IO]): IO[ProposalValue] =
    for {
      authority <- roundAuthority[IO](committee, committee)
      value <- proposalValue[IO, String](
        ConsensusDomain.DagL0,
        "synthetic-offline",
        4786L,
        parentHash,
        artifactHash,
        context,
        committee,
        committee,
        authority,
        Hash.empty,
        0L,
        EventTrigger,
        Proposal(artifactHash, authority.facilitatorsHash, parentHash, view = 0L, vcc = None),
        endTime
      )
    } yield value

  private def expected(value: ProposalValue)(implicit hasher: Hasher[IO]): IO[ProposalValue] =
    rederiveCertifiedValue[IO, String](
      value,
      ConsensusDomain.DagL0,
      "synthetic-offline",
      4786L,
      parentHash,
      artifactHash,
      context,
      value.roundStartFacilitators,
      value.roundStartCore
    )

  test("real producer -> real v35 validator: cold-parent red, selected green, unchanged upper+1 reject") { res =>
    implicit val hasher: Hasher[IO] = res._1
    implicit val provider: SecurityProvider[IO] = res._2
    for {
      pairs <- List.fill(4)(KeyPairGenerator.makeKeyPair[IO]).sequence
      ids = pairs.map(k => PeerId.fromId(k.getPublic.toId))
      committee = NonEmptySet.fromSetUnsafe(SortedSet.from(ids))
      candidate = computeCandidate(Some(1792109743000L))
      chosen <- IO.fromEither(
        ConsensusEndTime.selectFreshV35(candidate, parent, 0L, 1.minute, Some(5.minutes)).leftMap(new IllegalStateException(_))
      )
      uncapped <- build(committee, candidate)
      bounded <- build(committee, chosen)
      expectedValue <- expected(bounded)
      before <- validateValue[IO](uncapped, uncapped, None, 0L, parent, 1.minute, Some(5.minutes), ids.toSet, ids.toSet, 2.0 / 3.0)
      after <- validateValue[IO](bounded, expectedValue, None, 0L, parent, 1.minute, Some(5.minutes), ids.toSet, ids.toSet, 2.0 / 3.0)
      above = bounded.copy(consensusEndTime = Some(upper + 1L))
      aboveResult <- validateValue[IO](above, above, None, 0L, parent, 1.minute, Some(5.minutes), ids.toSet, ids.toSet, 2.0 / 3.0)
      nonMonotonic = bounded.copy(consensusEndTime = parent)
      lowerResult <- validateValue[IO](
        nonMonotonic,
        nonMonotonic,
        None,
        0L,
        parent,
        1.minute,
        Some(5.minutes),
        ids.toSet,
        ids.toSet,
        2.0 / 3.0
      )
    } yield
      expect.same(Left("consensus_end_time_above_view_bound"), before) &&
        expect.same(Some(upper), bounded.consensusEndTime) && expect.same(Right(bounded), after) &&
        expect.same(Left("consensus_end_time_above_view_bound"), aboveResult) &&
        expect.same(Left("consensus_end_time_not_monotonic"), lowerResult) &&
        expect.same(0L, bounded.committedView)
  }

  test("real v35 builder/validator preserves None and an ordinary within-bound median") { res =>
    implicit val hasher: Hasher[IO] = res._1
    implicit val provider: SecurityProvider[IO] = res._2
    for {
      pair <- KeyPairGenerator.makeKeyPair[IO]
      id = PeerId.fromId(pair.getPublic.toId)
      committee = NonEmptySet.one(id)
      results <- List(None, Some(parent.get + 50L)).traverse { clock =>
        val candidate = computeCandidate(clock)
        for {
          chosen <- IO.fromEither(
            ConsensusEndTime.selectFreshV35(candidate, parent, 0L, 1.minute, Some(5.minutes)).leftMap(new IllegalStateException(_))
          )
          value <- build(committee, chosen)
          rederived <- expected(value)
          validated <- validateValue[IO](value, rederived, None, 0L, parent, 1.minute, Some(5.minutes), Set(id), Set(id), 2.0 / 3.0)
        } yield expect.same(candidate, chosen) && expect.same(Right(value), validated)
      }
    } yield results.reduce(_ && _)
  }

  test("signed carried QC retains bytes/view/time; later-view mutation fails the real v35 validator") { res =>
    implicit val hasher: Hasher[IO] = res._1
    implicit val provider: SecurityProvider[IO] = res._2
    for {
      pairs <- List.fill(4)(KeyPairGenerator.makeKeyPair[IO]).sequence
      ids = pairs.map(k => PeerId.fromId(k.getPublic.toId))
      committee = NonEmptySet.fromSetUnsafe(SortedSet.from(ids))
      value <- build(committee, Some(upper))
      votes <- pairs.take(3).traverse(signOutcomeVote[IO](value, _).map(_._2))
      result <- buildProposalQc[IO](value, SortedMap.from(ids.take(3).zip(votes)), ids.toSet, ids.toSet, 2.0 / 3.0)
      qc <- IO.fromEither(result.leftMap(new IllegalStateException(_)))
      retainedBytes = qc.asJson.noSpaces.getBytes("UTF-8").toList
      rederived <- expected(qc.value)
      valid <- validateValue[IO](qc.value, rederived, Some(qc), 5L, parent, 1.minute, Some(5.minutes), ids.toSet, ids.toSet, 2.0 / 3.0)
      mutated = rederived.copy(consensusEndTime = Some(upper - 1L))
      invalid <- validateValue[IO](mutated, mutated, Some(qc), 5L, parent, 1.minute, Some(5.minutes), ids.toSet, ids.toSet, 2.0 / 3.0)
    } yield
      expect.same(Right(qc.value), valid) &&
        expect.same(Left("certified_value_carry_forward_mismatch"), invalid) &&
        expect.same(retainedBytes, qc.asJson.noSpaces.getBytes("UTF-8").toList) &&
        expect.same(qc.value.asJson.noSpaces, rederived.asJson.noSpaces) &&
        expect.same(0L, rederived.committedView) && expect.same(Some(upper), rederived.consensusEndTime)
  }
}
