package com.willow.domain.port.out;

import com.willow.domain.model.DiffFile;
import com.willow.domain.model.DiscussionThread;
import com.willow.domain.model.FileChange;
import com.willow.domain.model.IssueDetails;
import com.willow.domain.model.MergeRequestDetails;
import com.willow.domain.model.PipelineEvidence;

import java.util.List;
import java.util.Optional;

/**
 * Hexagonal outbound port abstracting all Source Control Management (e.g., GitLab) operations.
 */
public interface ScmPort {

    IssueDetails getIssue(String projectId, String issueIid);

    void updateIssueLabels(String projectId, String issueIid, List<String> addLabels, List<String> removeLabels);

    void postIssueComment(String projectId, String issueIid, String markdownBody);

    /** True when a note of the issue contains the text (for example a hidden marker). */
    default boolean hasIssueCommentContaining(String projectId, String issueIid, String text) {
        return false;
    }

    MergeRequestDetails getMergeRequest(String projectId, String mrIid);

    Optional<String> findOpenMergeRequestIidBySourceBranch(String projectId, String sourceBranch);

    List<DiffFile> getMergeRequestDiffs(String projectId, String mrIid);

    List<String> getMergeRequestCommitMessages(String projectId, String mrIid);

    List<DiscussionThread> getMergeRequestDiscussions(String projectId, String mrIid);

    void updateMergeRequest(String projectId, String mrIid, String newDescription, List<String> addLabels, List<String> removeLabels);

    void postMergeRequestComment(String projectId, String mrIid, String markdownBody);

    void updateMergeRequestComment(String projectId, String mrIid, String noteId, String markdownBody);

    void postInlineDiffComment(String projectId, String mrIid, String headSha, String baseSha, String startSha,
                               String filePath, int newLine, String markdownBody);

    void replyToDiscussion(String projectId, String mrIid, String discussionId, String markdownBody);

    Optional<String> getFileContent(String projectId, String filePath, String ref);

    String getDefaultBranch(String projectId);

    /**
     * Lists up to {@code maxPaths} file paths (not directories) in the repository at {@code ref},
     * in the forge's order. The list may be incomplete for large repositories.
     */
    List<String> listRepositoryFiles(String projectId, String ref, int maxPaths);

    void createBranch(String projectId, String branchName, String sourceRef);

    String commitChanges(String projectId, String branchName, String commitMessage, List<FileChange> changes);

    MergeRequestDetails createMergeRequest(String projectId, String sourceBranch, String targetBranch,
                                           String title, String description, List<String> labels);

    boolean hasOpenIssueFixMergeRequest(String projectId, String branchPrefix);

    /** Whether an open MR targets {@code targetBranch} from a source branch starting with {@code sourceBranchPrefix}. */
    default boolean hasOpenMergeRequestTargeting(String projectId, String targetBranch, String sourceBranchPrefix) {
        return false;
    }

    String getPipelineJobLog(String projectId, String jobId);

    List<String> getFailedJobIdsForPipeline(String projectId, String pipelineId);

    /** Status, test report summary and jobs of a pipeline; empty when the forge has no such pipeline. */
    default Optional<PipelineEvidence> getPipelineEvidence(String projectId, String pipelineId) {
        return Optional.empty();
    }
}
