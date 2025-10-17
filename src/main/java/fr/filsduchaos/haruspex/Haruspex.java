import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import io.github.cdimascio.dotenv.Dotenv;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.*;
import net.dv8tion.jda.api.events.session.ReadyEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.build.CommandData;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandData;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;
import net.dv8tion.jda.api.interactions.commands.build.Commands;
import net.dv8tion.jda.api.requests.GatewayIntent;
import net.dv8tion.jda.api.utils.MemberCachePolicy;
import org.jetbrains.annotations.NotNull;
import java.io.FileReader;
import java.io.FileWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Collectors;


public class Haruspex extends ListenerAdapter {

    // ========= CONFIGURATION =========
    private static final Dotenv dotenv = Dotenv.load();
    private static final String TOKEN = dotenv.get("DISCORD_TOKEN");

    // Rôles
    private static final long ROLE_CITOYENS      = 708391473321869312L;
    private static final long ROLE_TRIBUNS       = 705029224792195083L;
    private static final long ROLE_FONDATEURS    = 685578828843843594L;
    private static final long ROLE_CONSULS       = 666000394022944808L;
    private static final long ROLE_PONTIFEX_MAX  = 1169988835300610128L;

    // Salon unique
    private static final long CHANNEL_SUFFRAGIUM_ID = 1428718576856076358L;

    // Persistance
    private static final Path SAVE_PATH = Path.of("election_state.json");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private static class VotePair {
        long first, second;
        VotePair() {}
        VotePair(long f, long s) { first=f; second=s; }
    }
    private static class State {
        boolean votingOpen = false;
        Instant openAt = null;
        Instant closeAt = null;
        Map<Long, VotePair> votes = new ConcurrentHashMap<>();
    }
    private final State state = new State();

    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();

    // ========= MAIN =========
    public static void main(String[] args) throws Exception {
        JDA jda = JDABuilder.createDefault(TOKEN,
                        GatewayIntent.GUILD_MEMBERS,
                        GatewayIntent.GUILD_MESSAGES,
                        GatewayIntent.MESSAGE_CONTENT)
                .setMemberCachePolicy(MemberCachePolicy.ALL)
                .addEventListeners(new Haruspex())
                .build();
        jda.awaitReady();
        System.out.println("✅ Bot prêt !");
    }

    @Override
    public void onReady(@NotNull ReadyEvent event) {
        loadState();

        // Commandes
        List<CommandData> cmds = List.of(
                Commands.slash("votes", "Gestion des votes")
                        .addSubcommands(
                                new SubcommandData("open", "Ouvrir la période (Pontifex Maximus)")
                                        .addOptions(new OptionData(OptionType.INTEGER, "jours", "Durée en jours (défaut 7)", false)),
                                new SubcommandData("close", "Fermer la période (Pontifex Maximus)"),
                                new SubcommandData("status", "Afficher l'état des votes"),
                                new SubcommandData("results", "Annoncer les résultats et attribuer @Consuls (Consuls/Fondateurs)")
                        ),

                Commands.slash("vote", "Voter pour 2 membres éligibles (anonyme)")
                        .addOption(OptionType.USER, "premier", "Premier candidat", true)
                        .addOption(OptionType.USER, "second",  "Second candidat (différent du premier)", true),

                Commands.slash("vote_change", "Changer son vote (anonyme)")
                        .addOption(OptionType.USER, "premier", "Nouveau premier candidat", true)
                        .addOption(OptionType.USER, "second",  "Nouveau second candidat", true)
        );


        event.getJDA().getGuilds().forEach(g -> g.updateCommands().addCommands(cmds).queue());
        System.out.println("🔧 Commandes enregistrées.");

        // Vérification périodique fermeture auto
        scheduler.scheduleAtFixedRate(() -> {
            if (state.votingOpen && state.closeAt != null && Instant.now().isAfter(state.closeAt)) {
                state.votingOpen = false;
                saveState();
                System.out.println("Votes auto-fermés (échéance).");
            }
        }, 1, 60, TimeUnit.SECONDS);
    }

    @Override
    public void onSlashCommandInteraction(@NotNull SlashCommandInteractionEvent event) {
        // Restriction au salon suffragium
        if (event.getChannel().getIdLong() != CHANNEL_SUFFRAGIUM_ID) {
            event.reply("⚖️ Les commandes de vote ne sont autorisées que dans le salon **#suffragium**.")
                    .setEphemeral(true).queue();
            return;
        }

        switch (event.getName()) {
            case "votes" -> handleVotes(event);
            case "vote" -> handleVote(event, false);
            case "vote_change" -> handleVote(event, true);
        }
    }

    // ========= COMMANDES =========

    private void handleVotes(SlashCommandInteractionEvent event) {
        Guild g = event.getGuild();
        Member m = event.getMember();
        String sub = event.getSubcommandName();
        if (sub == null || g == null || m == null) return;

        switch (sub) {
            case "open" -> {
                if (!hasRole(m, ROLE_PONTIFEX_MAX)) {
                    event.reply("Seul le **Pontifex Maximus** peut ouvrir les votes.").setEphemeral(true).queue();
                    return;
                }
                int days = event.getOption("jours") != null ? (int) event.getOption("jours").getAsLong() : 7;
                state.votingOpen = true;
                state.openAt = Instant.now();
                state.closeAt = state.openAt.plus(Duration.ofDays(days));
                state.votes.clear();
                saveState();
                event.reply("✅ Votes **ouverts** pour " + days + " jours (jusqu’au " + fmt(state.closeAt) + ").")
                        .setEphemeral(false).queue();
            }

            case "close" -> {
                if (!hasRole(m, ROLE_PONTIFEX_MAX)) {
                    event.reply("Seul le **Pontifex Maximus** peut fermer les votes.").setEphemeral(true).queue();
                    return;
                }
                state.votingOpen = false;
                saveState();
                event.reply("🔒 Votes **fermés**.").setEphemeral(false).queue();
            }

            case "status" -> {
                String msg = state.votingOpen ?
                        "🟢 Ouverts jusqu’au **" + fmt(state.closeAt) + "**" :
                        "🔴 Fermés";
                event.reply(msg + "\n📊 Votes : **" + state.votes.size() + "**").setEphemeral(false).queue();
            }

            case "results" -> handleResults(event);
        }
    }

    private void handleVote(SlashCommandInteractionEvent event, boolean change) {
        Guild g = event.getGuild();
        Member voter = event.getMember();
        if (g == null || voter == null) return;

        if (!state.votingOpen) {
            event.reply("Les votes sont **fermés**.").setEphemeral(true).queue();
            return;
        }
        if (!hasRole(voter, ROLE_CITOYENS)) {
            event.reply("Seuls les **Citoyens** peuvent voter.").setEphemeral(true).queue();
            return;
        }

        User u1 = event.getOption("premier").getAsUser();
        User u2 = event.getOption("second").getAsUser();

        if (u1.getIdLong() == u2.getIdLong()) {
            event.reply("❌ Tu dois voter pour **deux personnes différentes**.").setEphemeral(true).queue();
            return;
        }

        Member m1 = g.getMember(u1);
        Member m2 = g.getMember(u2);

        if (!isEligible(m1) || !isEligible(m2)) {
            event.reply("❌ Les candidats doivent être **Tribuns**, **Fondateurs** ou **Consuls**.")
                    .setEphemeral(true).queue();
            return;
        }

        state.votes.put(voter.getIdLong(), new VotePair(m1.getIdLong(), m2.getIdLong()));
        saveState();
        event.reply(change ? "✏️ Ton vote a été **modifié**." : "🗳️ Ton vote a été **enregistré**.")
                .setEphemeral(true).queue();
    }

    private void handleResults(SlashCommandInteractionEvent event) {
        Guild g = event.getGuild();
        Member caller = event.getMember();
        if (g == null || caller == null) return;

        if (!(hasRole(caller, ROLE_CONSULS) || hasRole(caller, ROLE_FONDATEURS))) {
            event.reply("Seuls les **Consuls** ou **Fondateurs** peuvent annoncer les résultats.")
                    .setEphemeral(true).queue();
            return;
        }

        if (state.votingOpen) {
            event.reply("Les votes sont encore ouverts ! Ferme d’abord avec `/votes close`.").setEphemeral(true).queue();
            return;
        }

        if (state.votes.isEmpty()) {
            event.reply("Aucun vote enregistré.").setEphemeral(true).queue();
            return;
        }

        Map<Long, Integer> baseTally = tallyVotes(state.votes);
        List<Long> winners = resolveTopTwo(g, baseTally, state.votes);

        if (winners.size() < 2) {
            event.reply("Impossible de déterminer deux consuls après départage.").setEphemeral(true).queue();
            return;
        }

        // Message public
        Map<Long, Integer> displayTally = baseTally; // <- on réutilise le tally calculé juste avant

        StringBuilder sb = new StringBuilder("🏛️ **Résultats de l’élection**\n\n");
        displayTally.entrySet().stream()
                .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
                .forEach(e -> {
                    Member m = g.getMemberById(e.getKey());
                    boolean isWinner = winners.contains(e.getKey());
                    sb.append(isWinner ? "• 👑 " : "• ")
                            .append(m != null ? m.getAsMention() : ("Membre " + e.getKey()))
                            .append(" — ").append(e.getValue()).append(" voix\n");
                });

        sb.append("\n⚖️ **Consuls élus :** ")
                .append(winners.stream()
                        .map(id -> Optional.ofNullable(g.getMemberById(id))
                                .map(Member::getAsMention).orElse("Membre " + id))
                        .collect(Collectors.joining(" & ")));

        event.reply(sb.toString()).setEphemeral(false).queue();
    }

    // ========= ÉGALITÉS =========
    // -------- Détermination des 2 vainqueurs avec cascade de départages --------
    private List<Long> resolveTopTwo(Guild g, Map<Long, Integer> baseTally, Map<Long, VotePair> allVotes) {
        List<Map.Entry<Long,Integer>> sorted = baseTally.entrySet().stream()
                .sorted((a,b) -> Integer.compare(b.getValue(), a.getValue()))
                .toList();
        if (sorted.isEmpty()) return List.of();

        // 1) Première place
        int topScore = sorted.get(0).getValue();
        Set<Long> topSet = sorted.stream()
                .filter(e -> e.getValue() == topScore)
                .map(Map.Entry::getKey)
                .collect(Collectors.toCollection(LinkedHashSet::new));

        Long firstWinner = (topSet.size() == 1)
                ? topSet.iterator().next()
                : breakTieOnSet(g, topSet, allVotes);

        // 2) Deuxième place (exclure le premier)
        Map<Long,Integer> secondBase = new HashMap<>(baseTally);
        secondBase.remove(firstWinner);
        if (secondBase.isEmpty()) return List.of(firstWinner);

        List<Map.Entry<Long,Integer>> sorted2 = secondBase.entrySet().stream()
                .sorted((a,b) -> Integer.compare(b.getValue(), a.getValue()))
                .toList();
        int secondScore = sorted2.get(0).getValue();
        Set<Long> secondSet = sorted2.stream()
                .filter(e -> e.getValue() == secondScore)
                .map(Map.Entry::getKey)
                .collect(Collectors.toCollection(LinkedHashSet::new));

        Long secondWinner = (secondSet.size() == 1)
                ? secondSet.iterator().next()
                : breakTieOnSet(g, secondSet, filterVotesExcludingCandidate(allVotes, firstWinner));

        return List.of(firstWinner, secondWinner);
    }

    /** Départage sur un ensemble de candidats à égalité (citoyens ordinaires -> tribuns -> consuls -> tirage) */
    private Long breakTieOnSet(Guild g, Set<Long> tiedCandidates, Map<Long, VotePair> allVotes) {
        Long pick = pickIfUniqueTop(tallyRestricted(allVotes, tiedCandidates));
        if (pick != null) return pick;

        // Retire votes des citoyens ordinaires
        Map<Long, VotePair> step1 = filterVotes(allVotes, voterId -> {
            Member m = g.getMemberById(voterId);
            return m != null && (hasRole(m, ROLE_TRIBUNS) || hasRole(m, ROLE_FONDATEURS) || hasRole(m, ROLE_CONSULS));
        });
        pick = pickIfUniqueTop(tallyRestricted(step1, tiedCandidates));
        if (pick != null) return pick;

        // Retire votes des tribuns
        Map<Long, VotePair> step2 = filterVotes(step1, voterId -> {
            Member m = g.getMemberById(voterId);
            return m != null && !hasRole(m, ROLE_TRIBUNS);
        });
        pick = pickIfUniqueTop(tallyRestricted(step2, tiedCandidates));
        if (pick != null) return pick;

        // Retire votes des consuls
        Map<Long, VotePair> step3 = filterVotes(step2, voterId -> {
            Member m = g.getMemberById(voterId);
            return m != null && !hasRole(m, ROLE_CONSULS);
        });
        pick = pickIfUniqueTop(tallyRestricted(step3, tiedCandidates));
        if (pick != null) return pick;

        // Tirage au sort final
        List<Long> pool = new ArrayList<>(tiedCandidates);
        Collections.shuffle(pool, new java.security.SecureRandom());
        return pool.get(0);
    }

    private Map<Long, Integer> tallyRestricted(Map<Long, VotePair> votes, Set<Long> allowedCandidates) {
        Map<Long, Integer> t = new HashMap<>();
        for (VotePair vp : votes.values()) {
            if (allowedCandidates.contains(vp.first))  t.merge(vp.first, 1, Integer::sum);
            if (allowedCandidates.contains(vp.second)) t.merge(vp.second, 1, Integer::sum);
        }
        return t;
    }

    private Long pickIfUniqueTop(Map<Long, Integer> tally) {
        if (tally.isEmpty()) return null;
        int max = tally.values().stream().mapToInt(i -> i).max().orElse(0);
        List<Long> top = tally.entrySet().stream()
                .filter(e -> e.getValue() == max)
                .map(Map.Entry::getKey)
                .toList();
        return (top.size() == 1) ? top.get(0) : null;
    }

    private Map<Long, VotePair> filterVotes(Map<Long, VotePair> src, java.util.function.Predicate<Long> keepVoter) {
        Map<Long, VotePair> out = new HashMap<>();
        for (Map.Entry<Long, VotePair> e : src.entrySet()) {
            if (keepVoter.test(e.getKey())) out.put(e.getKey(), e.getValue());
        }
        return out;
    }

    private Map<Long, VotePair> filterVotesExcludingCandidate(Map<Long, VotePair> src, long excludedCandidate) {
        Map<Long, VotePair> out = new HashMap<>();
        for (Map.Entry<Long, VotePair> e : src.entrySet()) {
            VotePair vp = e.getValue();
            long a = vp.first, b = vp.second;
            if (a == excludedCandidate && b == excludedCandidate) continue;
            if (a == excludedCandidate && b != excludedCandidate) {
                out.put(e.getKey(), new VotePair(b, b));
            } else if (b == excludedCandidate && a != excludedCandidate) {
                out.put(e.getKey(), new VotePair(a, a));
            } else {
                out.put(e.getKey(), vp);
            }
        }
        return out;
    }


    // ========= UTILS =========
    private Map<Long,Integer> tallyVotes(Map<Long, VotePair> votes) {
        Map<Long,Integer> tally = new HashMap<>();
        for (VotePair vp : votes.values()) {
            tally.merge(vp.first,1,Integer::sum);
            tally.merge(vp.second,1,Integer::sum);
        }
        return tally;
    }

    private boolean hasRole(Member m, long roleId) {
        if (m == null) return false;
        return m.getRoles().stream().anyMatch(r -> r.getIdLong() == roleId);
    }
    private boolean isEligible(Member m) {
        return hasRole(m, ROLE_TRIBUNS) || hasRole(m, ROLE_FONDATEURS) || hasRole(m, ROLE_CONSULS);
    }
    private String fmt(Instant t) {
        return DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm")
                .withZone(ZoneId.systemDefault()).format(t);
    }

    // ========= PERSISTENCE =========
    private synchronized void saveState() {
        try (FileWriter w = new FileWriter(SAVE_PATH.toFile())) {
            GSON.toJson(state, w);
        } catch (Exception e) { e.printStackTrace(); }
    }
    private synchronized void loadState() {
        try {
            if (!Files.exists(SAVE_PATH)) return;
            try (FileReader r = new FileReader(SAVE_PATH.toFile())) {
                State s = GSON.fromJson(r, State.class);
                if (s != null) {
                    state.votingOpen = s.votingOpen;
                    state.openAt = s.openAt;
                    state.closeAt = s.closeAt;
                    state.votes = new ConcurrentHashMap<>(s.votes);
                }
            }
        } catch (Exception e) { e.printStackTrace(); }
    }
}
