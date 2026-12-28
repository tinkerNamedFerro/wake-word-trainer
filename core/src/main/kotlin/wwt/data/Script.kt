package wwt.data

/**
 * Lines to read aloud, so recording needs no thought. [sentences] use the wake
 * word the everyday way (which must not trigger); [reading] never uses it.
 */
object Script {
    private val COMPUTER = """
        I need to restart my computer before the meeting.
        My computer has been running slowly all week.
        Can you help me move the computer to the other desk?
        She left her computer on the kitchen table again.
        The computer in the study is still switched on.
        He bought a new computer for his daughter.
        Is your computer plugged in or running on battery?
        I spent the whole afternoon at the computer.
        That old computer takes forever to start up.
        Don't spill your coffee on the computer.
        Computer science was my favourite subject.
        Computer games are not what they used to be.
        I think the computer is the problem, not the internet.
        We should back up the computer this weekend.
        The repair shop said the computer is fine.
        Where did you put the computer charger?
        Turn off the computer when you are finished.
        A computer can't tell you how you feel.
        The library has a computer you can use.
        My first computer had a tiny green screen.
        The computer keeps asking me for a password.
        I was on the computer until two in the morning.
        They installed a computer in every classroom.
        Honestly, the computer froze right in the middle of it.
        Could you check the computer for updates?
        It's all saved on the work computer.
        The new computer arrived on Tuesday.
        Every computer in the office went down at once.
        He talks to his computer like it can hear him.
        We watched the film on the computer.
        Grandma wants to learn how to use a computer.
        The computer fan is making that noise again.
        I left the photos on my old computer.
        Would a faster computer actually help?
        She fixes computers for a living, so ask her about your computer.
        Nobody touched the computer while you were out.
        The cat loves sleeping next to the computer.
        You can do that from any computer with a browser.
        I dropped the computer down the stairs.
        The kids are fighting over the computer.
        What kind of computer do you have these days?
        The computer says the file doesn't exist.
        Let me write that down before the computer crashes.
        Our neighbour builds computer parts in a factory.
        If the computer is off, the printer won't work.
        I like the computer, but the keyboard is terrible.
        That scene where the captain asks the computer for tea is great.
        On the ship they just say the word and the computer answers.
        He said the computer was too expensive.
        Please don't unplug the computer while it's updating.
    """

    private val ANY = listOf(
        "I wrote the word %s on the whiteboard.",
        "Someone mentioned %s during dinner last night.",
        "%s is not a word I expected to hear today.",
        "She asked me how to spell %s.",
        "We were talking about %s on the drive home.",
        "If you hear %s in a story, don't take it seriously.",
        "He kept saying %s as if it explained everything.",
        "There is a book with %s in the title.",
        "My friend thinks %s sounds a bit odd.",
        "The last thing I read about %s was very short.",
        "They picked %s from a long list of names.",
        "You could use %s in the next sentence too.",
        "Was it %s or something that rhymes with it?",
        "I said %s quietly, without meaning anything by it.",
        "The answer to the quiz question was %s.",
    )

    private val READING = """
        The morning train was late and the platform was crowded.
        A commuter beside me was reading the sports pages.
        Please come here and have a look at this.
        We can compute the total once everyone has paid.
        Complete the form and send it back by Friday.
        The committee will compare both proposals next week.
        She has been computing the figures since lunch.
        It was a comfortable chair with a faded blue cushion.
        The company picnic moved indoors because of the rain.
        Could you pass the butter and close the window?
        My daughter wants a puppy for her birthday.
        The soup needs a little more salt and some pepper.
        We drove along the coast until the sun went down.
        He is a competent cook but a terrible cleaner.
        The museum opens at ten and closes at five.
        I can't remember where I parked the car.
        Turn left at the second set of traffic lights.
        The garden looks wonderful after all that work.
        Their conversation continued late into the night.
        A gentle wind carried the smell of fresh bread.
        What time does the film start tonight?
        The pool is closed for cleaning this afternoon.
        Remember to water the plants while we're away.
        The new cafe on the corner makes excellent coffee.
        He promised to call as soon as he landed.
        Nine hundred and forty two people signed the petition.
        The weather should be fine for most of the week.
        I would rather walk than wait for the bus.
        She composed a short letter and posted it that day.
        Keep the receipt in case you need to return it.
    """

    private fun lines(block: String) = block.trimIndent().lines().map { it.trim() }.filter { it.isNotEmpty() }

    fun sentences(word: String): List<String> =
        if (word.equals("computer", ignoreCase = true)) {
            lines(COMPUTER)
        } else {
            ANY.map { it.replace("%s", word).replaceFirstChar(Char::uppercase) }
        }

    fun reading(word: String): List<String> {
        val spoken = Regex("(?<![\\p{L}\\p{N}])${Regex.escape(word.trim())}(?![\\p{L}\\p{N}])", RegexOption.IGNORE_CASE)
        return lines(READING).filterNot { spoken.containsMatchIn(it) }
    }
}

/**
 * Knows when a line has been read: some speech, then a pause. Fed the level of
 * each 100 ms of microphone audio.
 */
class LineAdvance(private val speechMs: Int = 600, private val pauseMs: Int = 700) {
    private var floor = 0f
    private var heard = 0
    private var quiet = 0

    fun push(levelDb: Float): Boolean {
        // the floor follows quiet at once and creeps up in a noisier room
        floor = if (levelDb < floor) levelDb else floor + 0.05f
        if (levelDb > floor + 15f) {
            heard += 100
            quiet = 0
        } else if (heard > 0) {
            quiet += 100
        }
        if (quiet >= pauseMs) {
            val read = heard >= speechMs
            heard = 0
            quiet = 0
            return read
        }
        return false
    }
}
