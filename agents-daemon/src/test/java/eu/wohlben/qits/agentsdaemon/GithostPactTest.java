package eu.wohlben.qits.agentsdaemon;

import static org.junit.jupiter.api.Assertions.assertEquals;

import eu.wohlben.qits.pact.consumer.ConsumerPact;
import eu.wohlben.qits.pact.consumer.GoldenInteraction;
import eu.wohlben.qits.pact.consumer.GoldenMasters;
import eu.wohlben.qits.pact.consumer.Trigger;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * <b>What this daemon asks the githost, and why</b>: a repository's name and project by its id,
 * {@code getRepositoryRecord} — {@code GET /githost/api/repository-records/{repositoryId}} — for an
 * {@code SCMPublishCommit} that carries only {@code repoId} ({@link RepositoryNames}). Recorded in
 * the state {@value #STATE}. The pact is {@code
 * pacts/qits-agents-daemon_qits-githost-goservice.json}.
 */
class GithostPactTest {

  static final GoldenMasters GITHOST = GoldenMasters.of("qits-githost-goservice", "qits-githost");

  static final String STATE = "a project with repository rows";

  static final GoldenInteraction REPOSITORY =
      GoldenInteraction.of(Trigger.event("SCMPublishCommit").from("MainFollower"), STATE, "getRepositoryRecord")
          .consumes("repository.name", "repository.projectId");

  static final ConsumerPact PACT = ConsumerPact.of(AgentsServicePactTest.CONSUMER, GITHOST, REPOSITORY);

  @Test
  void aCommitWithoutANameIsNamedByItsRepositoryId() {
    PACT.run(
        REPOSITORY,
        (url, recorded) -> {
          var repository = GITHOST.json(STATE, REPOSITORY.operationId()).path("repository");
          RepositoryNames names = new RepositoryNames(HttpAgentsDoors.client(), url, "a-token");
          Optional<String> name =
              names.nameOf(recorded.params().get("repositoryId"), repository.path("projectId").asText());
          assertEquals(Optional.of(repository.path("name").asText()), name);
        });
  }

  @Test
  void theCommittedPactIsWhatTheRowsWrite() {
    PACT.compareOrWritePactFile();
  }

  @Test
  void everyInteractionCarriesBothReferences() {
    PACT.assertEveryInteractionCarriesBothReferences();
    assertEquals(1, PACT.recorded().size(), "the row is recorded: " + PACT.unrecorded());
  }
}
