package cz.humblej.squares.server.submission;

record SubmissionMutation(GameSubmissionStatusResponse status, boolean created, boolean eligible) {
    String eligibility() {
        return eligible ? "ELIGIBLE" : "INELIGIBLE";
    }
}
