package com.flick.sender.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Release names in the shapes people's files really have, drawn from the test corpora of
 * Radarr, Sonarr, parse-torrent-name and parse-torrent-title plus names that broke earlier
 * versions. Each row is the full original filename and the simplified name it must show.
 */
class VideoNamesCorpusTest {

    @Test fun everyCorpusNameSimplifiesToItsTitle() {
        val failures = Corpus.mapNotNull { (name, expected) ->
            val shown = VideoNames.parseStrictForTest(name).displayName
            if (shown == expected) null else "$name\n    expected: $expected\n    shown:    $shown"
        }
        if (failures.isNotEmpty()) fail("${failures.size} names simplified wrongly:\n" + failures.joinToString("\n"))
    }

    @Test fun noCorpusNameShowsATechnicalTag() {
        // `Remux.mkv` and `The Atmos Show` are names whose only words are tag-like.
        val leaks = Corpus.filter { (_, expected) -> leakIn(expected) == null }.mapNotNull { (name, _) ->
            val shown = VideoNames.parseStrictForTest(name).displayName
            leakIn(shown)?.let { "$name -> $shown (\"$it\")" }
        }
        if (leaks.isNotEmpty()) fail("${leaks.size} names still show a tag:\n" + leaks.joinToString("\n"))
    }

    /**
     * Every title, with every tag style, separator, year form and letter case, must come out as
     * just the title. This is the guard for names nobody has written down yet.
     */
    @Test fun anyTitleWithAnyTagsSimplifiesToTheTitle() {
        val failures = mutableListOf<String>()
        var checked = 0
        for (title in Titles) for (tags in TagTails) for (year in YearForms) for (separator in Separators) {
            if (separator != " " && title.any { it == ',' || it == '.' || it == '&' }) continue
            // With no year, `The Good German Hindi 720p` cannot be told from a German release
            // dubbed in Hindi; those pairs are left out.
            if (year == null && title.endsWith("German") && tags.substringBefore(' ') in LanguageLeads) continue
            for (case in Cases) {
                val name = case.apply(compose(title, year, tags, separator)) + ".mkv"
                val parsed = VideoNames.parseStrictForTest(name)
                val expected = if (year == null) title else "$title (2019)"
                checked++
                val matches = parsed.displayName.equals(expected, ignoreCase = true) &&
                    parsed.title.equals(title, ignoreCase = true) &&
                    parsed.year == (if (year == null) null else 2019) &&
                    parsed.season == null && parsed.episode == null
                if (!matches) failures += "$name -> ${parsed.displayName} (title=${parsed.title}, year=${parsed.year})"
            }
        }
        assertTrue("only $checked combinations ran", checked > 5_000)
        if (failures.isNotEmpty()) {
            fail("${failures.size} of $checked combinations went wrong:\n" + failures.take(40).joinToString("\n"))
        }
    }

    @Test fun anyShowWithAnyTagsKeepsOnlyTitleAndEpisode() {
        val failures = mutableListOf<String>()
        for (title in Titles) for (tags in TagTails) for (separator in Separators) {
            if (separator != " " && title.any { it == ',' || it == '.' || it == '&' }) continue
            for (marker in listOf("S02E05", "s02e05", "2x05")) {
                val name = listOf(title.replace(" ", separator), marker, tags.replace(" ", separator))
                    .joinToString(separator) + ".mkv"
                val parsed = VideoNames.parseStrictForTest(name)
                val ok = parsed.displayName == "$title S02E05" && parsed.season == 2 && parsed.episode == 5
                if (!ok) failures += "$name -> ${parsed.displayName}"
            }
        }
        if (failures.isNotEmpty()) fail("${failures.size} episode names went wrong:\n" + failures.take(40).joinToString("\n"))
    }

    /** Names built at random from title words, tags, markers, brackets and separators. */
    @Test fun noNameMakesTheParserThrowOrShowNothing() {
        val random = java.util.Random(20_261_229)
        val pieces = FuzzPieces + Titles.flatMap { it.split(' ') } + TagTails.flatMap { it.split(' ') }
        val failures = mutableListOf<String>()
        repeat(30_000) {
            val name = buildString {
                repeat(1 + random.nextInt(9)) {
                    if (isNotEmpty()) append(Joints[random.nextInt(Joints.size)])
                    append(pieces[random.nextInt(pieces.size)])
                }
                append(".mkv")
            }
            val parsed = try {
                VideoNames.parseStrictForTest(name)
            } catch (e: RuntimeException) {
                failures += "$name threw $e"
                return@repeat
            }
            if (parsed.displayName.isBlank()) failures += "$name showed nothing"
        }
        if (failures.isNotEmpty()) fail("${failures.size} names broke the parser:\n" + failures.take(40).joinToString("\n"))
    }

    private fun compose(title: String, year: String?, tags: String, separator: String): String {
        val parts = listOfNotNull(title, year, tags).map { it.replace(" ", separator) }
        return parts.joinToString(separator)
    }

    /** An independent list of what must never be shown, kept apart from the parser's own. */
    private fun leakIn(shown: String): String? = LeakPatterns.firstNotNullOfOrNull { it.find(shown)?.value }

    private enum class Case {
        AS_WRITTEN, LOWER, UPPER;

        fun apply(name: String): String = when (this) {
            AS_WRITTEN -> name
            LOWER -> name.lowercase()
            UPPER -> name.uppercase()
        }
    }

    private companion object {
        val Cases = Case.entries

        val Separators = listOf(" ", ".", "_")

        val LanguageLeads = setOf("Dual", "Hindi")

        val Joints = listOf(" ", ".", "_", "-", " - ", "[", "]", "(", ")", "", "+", " .")

        val FuzzPieces = listOf(
            "S01E01", "S01", "E01", "Season", "Episode", "Ep", "2", "01", "1x02", "2019", "1984", "2049",
            "Complete", "The", "A", "Web", "WEB", "English", "GERMAN", "3D", "Clean", "Rip", "Proper",
            "-", "–", "(2019)", "[1080p]", "www.Example.com", "@Channel", "Join", "4K", "HDR", "DV", "x264",
            "10bit", "5.1", "2.5GB", "Extended", "Director's", "Cut", "Final", "IV", "Vol.", "Part", "...",
            "#", "*", "%20", "Galaxy", "S23", "Dual", "Audio", "END", "v2", "[ABCD1234]", "【", "】", "&",
        )

        val YearForms = listOf(null, "2019", "(2019)", "[2019]")

        val Titles = listOf(
            "Interstellar", "The Dark Knight", "Spider-Man", "Blade Runner 2049", "Ocean's Eleven",
            "Fast & Furious 6", "WALL-E", "Perfect Days", "Charlotte's Web", "Planet Earth II",
            "Crouching Tiger, Hidden Dragon", "Mr. Nobody", "The Good German", "Dune Part Two",
            "Star Wars Episode IV A New Hope", "Mission Impossible - Dead Reckoning Part One",
        )

        val TagTails = listOf(
            "1080p", "10bit", "10 bit", "10-bit", "1080p 10bit", "720p", "2160p", "4K", "UHD", "HDR",
            "DV", "HDR10+", "2160p 4K HDR DV 10bit", "HEVC 10-bit", "x264", "x265-RARBG", "h.264",
            "H 264-NTb", "2160p UHD BluRay x265 10bit HDR DTS-HD MA 5.1-GROUP", "WEB-DL 1080p H.264 AAC",
            "720p HDTV x264-GRP", "1080p WEBRip x265 10bit AAC5.1-[YTS.MX]", "[1080p]", "(10bit HEVC)",
            "[2160p] [4K] [WEB] [5.1] [YTS.MX]", "DDP5.1 Atmos DV HDR10+ H.265-FLUX", "60fps", "2.5GB",
            "BRRip XviD", "REMASTERED 1080p BluRay", "PROPER 1080p WEB", "NF WEB-DL DDP5.1 H 264-NTb",
            "Dual Audio Hindi English 1080p", "Hindi 720p HDRip x264 AAC 1GB ESub", "DD 5.1", "5.1 x264",
            "- 1080p", "- YIFY", "BluRay 1080p DTS AC3 x264-MgB", "IMAX 2160p WEB-DL DDP5.1 Atmos DV HDR10 H.265",
            "1080p AMZN WEB-DL DDP5.1 H.264-TEPES", "HDTVRip x264 AAC 5.1 [2.2GB] - QRips",
        )

        val LeakPatterns = listOf(
            Regex("(?i)\\b\\d{3,4}[pi]\\b"),
            Regex("(?i)\\b\\d{1,2}[ -]?bits?\\b"),
            Regex("(?i)\\b[xh][ .]?26[45]\\b"),
            Regex("(?i)\\b(hevc|avc|xvid|divx|av1|vp9)\\b"),
            Regex("(?i)\\b(hdr10\\+?|hdr|dovi|sdr)\\b"),
            Regex("(?i)\\b(blu-?ray|bdrip|brrip|web-?dl|webrip|hdtv|hdrip|dvdrip|remux|uhd)\\b"),
            Regex("(?i)\\b(aac|ac3|eac3|ddp?\\d|dts(-hd)?|truehd|atmos|flac|opus)\\b"),
            Regex("(?i)\\b\\d\\.\\d ?ch\\b|\\b[257]\\.1\\b"),
            Regex("(?i)\\b\\d+(\\.\\d+)? ?(mb|gb)\\b"),
            Regex("(?i)\\b\\d{2,3} ?fps\\b"),
            Regex("(?i)\\b(yts|yify|rarbg|eztv|esub|esubs)\\b"),
            Regex("(?i)\\b(amzn|nf|dsnp|atvp|hmax|hulu)\\b"),
            Regex("(?i)\\b(proper|repack|remastered|internal)\\b"),
            Regex("[\\[\\]{}]"),
            Regex("(?i)\\b(mkv|mp4)\\b"),
        )

        val Corpus: List<Pair<String, String>> = """
            Charlotte's Web (1973).mkv	Charlotte's Web (1973)
            Charlotte's.Web.2006.1080p.BluRay.x264.mkv	Charlotte's Web (2006)
            Charlotte's Web 1080p.mkv	Charlotte's Web
            Movie Name WEB 1080p.mkv	Movie Name
            Johnny English 2003 1080p BluRay x264.mkv	Johnny English (2003)
            The English Patient (1996) 1080p.mkv	The English Patient (1996)
            The.Good.German.2006.720p.BluRay.x264.mkv	The Good German (2006)
            Blade.Runner.2049.2017.2160p.UHD.BluRay.x265.10bit.HDR.DTS-HD.MA.TrueHD.7.1.Atmos-SWTYBLZ.mkv	Blade Runner 2049 (2017)
            Blade Runner 2049 (2017) [2160p] [4K] [BluRay] [5.1] [YTS.MX].mkv	Blade Runner 2049 (2017)
            Wonder Woman 1984 (2020) 2160p HDR.mkv	Wonder Woman 1984 (2020)
            Wonder Woman 1984 (2020) WEBDL-2160p.mkv	Wonder Woman 1984 (2020)
            2001.A.Space.Odyssey.1968.2160p.UHD.BluRay.x265.mkv	2001 A Space Odyssey (1968)
            1917.2019.1080p.BluRay.x264.mkv	1917 (2019)
            Oppenheimer.2023.IMAX.2160p.WEB-DL.DDP5.1.Atmos.DV.HDR10.H.265-FLUX.mkv	Oppenheimer (2023)
            Oppenheimer.2023.2160p.MA.WEB-DL.DUAL.DTS.HD.MA.5.1+DD+5.1.DV-HDR.H.265-TheBiscuitMan.mkv	Oppenheimer (2023)
            Oppenheimer.2023.BluRay.1080p.DTS-HD.MA.5.1.AVC.REMUX-FraMeSToR.mkv	Oppenheimer (2023)
            Dune.Part.Two.2024.2160p.WEB-DL.DDP5.1.Atmos.DV.HDR10P.H.265-FLUX.mkv	Dune Part Two (2024)
            Dune Part Two (2024) 4K HDR DV 10bit.mkv	Dune Part Two (2024)
            Dune Part Two 4K HDR DV 10bit.mkv	Dune Part Two
            Interstellar 2014 1080p 10bit.mkv	Interstellar (2014)
            Interstellar 1080p 10bit.mkv	Interstellar
            Interstellar.10bit.mkv	Interstellar
            Interstellar [10bit].mkv	Interstellar
            Interstellar (10bit HEVC).mkv	Interstellar
            Interstellar - 1080p.mkv	Interstellar
            Interstellar_1080p_10bit_x265.mkv	Interstellar
            interstellar-1080p-10bit.mkv	Interstellar
            Interstellar-4K.mkv	Interstellar
            Interstellar 10 bit.mkv	Interstellar
            Interstellar 5.1 x264.mkv	Interstellar
            Interstellar 2.5GB.mkv	Interstellar
            Interstellar DD 5.1.mkv	Interstellar
            Interstellar (2014) CAM ENG x264 AAC-CPG	Interstellar (2014)
            The Matrix (1999) 2160p HDR 10bit HEVC DTS-HD MA 5.1.mkv	The Matrix (1999)
            The.Matrix.1999.REMASTERED.2160p.UHD.BluRay.x265.10bit.HDR.mkv	The Matrix (1999)
            Planet.Earth.II.2016.2160p.UHD.BluRay.x265.mkv	Planet Earth II (2016)
            Planet Earth II 4K.mkv	Planet Earth II
            Step Up 3D (2010) 1080p.mkv	Step Up 3D (2010)
            Avatar.The.Way.of.Water.2022.3D.1080p.BluRay.Half-SBS.x264.mkv	Avatar The Way of Water (2022)
            Spider-Man.Across.the.Spider-Verse.2023.1080p.WEBRip.x265.10bit.AAC5.1-[YTS.MX].mp4	Spider-Man Across the Spider-Verse (2023)
            Mr. Nobody (2009) 1080p.mkv	Mr. Nobody (2009)
            Mr. Nobody	Mr. Nobody
            Se7en.1995.REMASTERED.1080p.BluRay.mkv	Se7en (1995)
            The Social Network 2010 1080p BrRip x264 YIFY.mp4	The Social Network (2010)
            Parasite (2019) [1080p] [BluRay] [5.1] [YTS.MX].mp4	Parasite (2019)
            Perfect Days (2023) [2160p] [4K] [WEB] [5.1] [YTS.MX].mkv	Perfect Days (2023)
            Perfect.Days.2023.1080p.WEB.h264-EDITH.mkv	Perfect Days (2023)
            Godzilla Minus One 2023 1080p WEB-DL HEVC x265 5.1 BONE.mkv	Godzilla Minus One (2023)
            Killers of the Flower Moon 2023 2160p UHD Blu-ray Remux HEVC DV DTS-HD MA 5.1-HDT.mkv	Killers of the Flower Moon (2023)
            Indiana Jones and the Last Crusade 1989 BluRay 1080p DTS AC3 x264-MgB	Indiana Jones and the Last Crusade (1989)
            Point.Break.1991.2160p.Blu-ray.Remux.DV.HDR.HEVC.DTS-HD.MA.5.1-CiNEPHiLES.mkv	Point Break (1991)
            Sleepy.Hollow.1999.BluRay.1080p.2Audio.DTS-HD.HR.5.1.x265.10bit-ALT	Sleepy Hollow (1999)
            The.Equalizer.3.2023.BluRay.1080p.DTS-HD.MA.5.1.x264-MTeam	The Equalizer 3 (2023)
            How.To.Train.Your.Dragon.2.2014.1080p.BluRay.ENG.LATINO.DTS-HD.Master.H264-BEN.THE.MEN	How To Train Your Dragon 2 (2014)
            Ghostbusters.Frozen.Empire.2024.1080p.BluRay.ENG.LATINO.HINDI.ITA.DTS-HD.Master.5.1.H264-BEN.THE.MEN	Ghostbusters Frozen Empire (2024)
            The Shawshank Redemption 1994.MULTi.1080p.Blu-ray.DTS-HDMA.5.1.HEVC-DDR[EtHD]	The Shawshank Redemption (1994)
            The Shawshank Redemption 1994 1080p BluRay DDP 5 1 x265-EDGE2020 mkv	The Shawshank Redemption (1994)
            The French Connection 1971 Remastered BluRay 1080p REMUX AVC DTS-HD MA 5 1-LEGi0N	The French Connection (1971)
            Jurassic.World.Dominion.CUSTOM.EXTENDED.2022.2160p.MULTi.VF2.UHD.Blu-ray.REMUX.HDR.DoVi.HEVC.DTS-X.DTS-HDHRA.7.1-MOONLY.mkv	Jurassic World Dominion (2022)
            The Flash 2023 WEBRip 1080p DTS DD+ 5.1 Atmos x264-MgB	The Flash (2023)
            Deadpool (2016) [2160p] [7.1 AAC ENG] [5.1 AAC ENG FRE GER ITA SPA] [COMMENTARY] [Multi-Sub] [10bit] [UHD] [HEVC] [x265] [pseudo].mkv	Deadpool (2016)
            Blood Diamond (2006) 1080p BluRay H264 DolbyD 5 1 + nickarad mp4	Blood Diamond (2006)
            Rogue One 2016 1080p BluRay x264-SPARKS	Rogue One (2016)
            Apollo 13 (1995) [1080p] [WEB-DL] [x264] [E-AC3-S78] [Lektor PL]	Apollo 13 (1995)
            4.20.Massacre.2018.1080p.BluRay.x264.AAC-[YTS.MX].mp4	4.20 Massacre (2018)
            I.S.S.2023.P.WEB-DL.1O8Op.mkv	I.S.S. (2023)
            V.H.S.2.2013.LIMITED.720p.BluRay.x264-GECKOS	V.H.S. 2 (2013)
            Extraction.2020.720p.NF.WEB-DL.Dual.Atmos.5.1.x264-BonsaiHD	Extraction (2020)
            The.Mummy.2017.1080p.AMZN.WEBRip.DD5.1.H.264-GalaxyRG	The Mummy (2017)
            Amazon.Queen.2021.720p.AMZN.WEBRip.800MB.x264-GalaxyRG	Amazon Queen (2021)
            Nocturnal Animals 2016 VFF 1080p BluRay DTS HEVC-HD2	Nocturnal Animals (2016)
            Guilty (2020) NF Original 720p WEBRip [Hindi + English] AAC DD-5.1 ESub x264 - Shadow.mkv	Guilty (2020)
            Adbhut (2024) Hindi 1080p HDTVRip x264 AAC 5.1 [2.2GB] - QRips	Adbhut (2024)
            Desperation 2006 Multi Pal DvdR9-TBW1973	Desperation (2006)
            The Killer's Game 2024 PL 1080p WEB-DL H264 DD5.1-S56	The Killer's Game (2024)
            Lucy 2014 Dual-Audio WEBRip 1400Mb	Lucy (2014)
            Red.Sonja.Queen.Of.Plagues.2016.BDRip.x264-W4F[PRiME]	Red Sonja Queen Of Plagues (2016)
            Return.To.Snowy.River.1988.iNTERNAL.DVDRip.x264-W4F[PRiME]	Return To Snowy River (1988)
            Jack.And.The.Cuckoo-Clock.Heart.2013.BRRip XViD	Jack And The Cuckoo-Clock Heart (2013)
            One Shot [2014] DVDRip XViD-ViCKY	One Shot (2014)
            Sin.City.A.Dame.to.Kill.For.2014.1080p.BluRay.x264-SPARKS	Sin City A Dame to Kill For (2014)
            X-Men.Days.of.Future.Past.2014.1080p.WEB-DL.DD5.1.H264-RARBG	X-Men Days of Future Past (2014)
            Annabelle.2014.1080p.PROPER.HC.WEBRip.x264.AAC.2.0-RARBG	Annabelle (2014)
            Kick.Ass.2.2013.German.DTS.DL.720p.BluRay.x264-Pate_	Kick Ass 2 (2013)
            Movie.Hills.2019.German.DL.AC3.Dubbed.1080p.BluRay.x264-muhHD	Movie Hills (2019)
            Sin.Movie.2005.RECUT.EXTENDED.German.DL.1080p.BluRay.x264-DETAiLS	Sin Movie (2005)
            My Movie 1999 German Bluray	My Movie (1999)
            A.Movie.Name.(1998)	A Movie Name (1998)
            (1995) Movie Name	Movie Name (1995)
            (500).Days.Of.Movie.(2009).DTS.1080p.BluRay.x264.NLsubs	(500) Days Of Movie (2009)
            Fear Street 1994 (2021) 1080p WEBRip 5.1 x264 -YTS	Fear Street 1994 (2021)
            [MTBB] Kimi no Na wa. (2016) v2 [97681524].mkv	Kimi no Na wa (2016)
            [sam] Toward the Terra (1980) [BD 1080p TrueHD].mkv	Toward the Terra (1980)
            [sam] Goblin Slayer - Goblin's Crown [BD 1080p FLAC] [CD298D48].mkv	Goblin Slayer - Goblin's Crown
            [naiyas] Fate Stay Night - Unlimited Blade Works Movie [BD 1080P HEVC10 QAACx2 Dual Audio]	Fate Stay Night - Unlimited Blade Works Movie
            [DVDRip-ITA]The Fast and the Furious: Tokyo Drift [CR-Bt]	The Fast and the Furious: Tokyo Drift
            [Taxi 1998] [BDRemux Rutracker.org].mkv	Taxi (1998)
            www.ExampleSite.mx - Leo (2023) Tamil 4K WEB-DL HDR - 2160p - x265.mkv	Leo (2023)
            www.ExampleSite.phd - Oppenheimer (2023) English BluRay - 1080p - x264 - (DTS 5.1) - 7.3GB - ESub.mkv	Oppenheimer (2023)
            www.ExampleSite.com   -    14.Peaks.Nothing.Is.Impossible.2021.1080p.WEB.h264-RUMOUR	14 Peaks Nothing Is Impossible (2021)
            www.ExampleSite.com   -    Anatomy Of A Fall (2023)	Anatomy Of A Fall (2023)
            [ www.ExampleSite.cd ] -Sons.of.Anarchy.S07E07.720p.HDTV.X264-DIMENSION	Sons of Anarchy S07E07
            [YTS.MX] Movie Name (2020).mp4	Movie Name (2020)
            Severance (2022) - S02E01 - Hello, Ms. Cobel [ATVP WEBDL-2160p][HDR10][EAC3 Atmos 5.1][h265]-FLUX.mkv	Severance (2022) S02E01
            Severance.S02E01.Hello.Ms.Cobel.2160p.ATVP.WEB-DL.DDP5.1.Atmos.DV.HDR.H.265-FLUX.mkv	Severance S02E01
            Shogun.2024.S01E01.Anjin.1080p.DSNP.WEB-DL.DDP5.1.H.264-NTb.mkv	Shogun (2024) S01E01
            The Bear S03E01 1080p 10bit WEBRip 6CH x265 HEVC-PSA.mkv	The Bear S03E01
            The.Bear.S03.COMPLETE.1080p.HULU.WEB.H264-SuccessfulCrab[TGx]	The Bear S03
            Breaking Bad - S05E14 - Ozymandias (1080p BluRay x265 10bit Silence).mkv	Breaking Bad S05E14
            Friends.mp4	Friends
            friends.s01e01.720p.bluray.x264-psychd.mkv	Friends S01E01
            Friends.1994.INTEGRALE.MULTI.1080p.WEB-DL.H265-FTMVHD	Friends (1994)
            The.Office.US.S01E01.Pilot.720p.WEB-DL.mkv	The Office US S01E01
            Doctor.Who.2005.S01E01.Rose.1080p.mkv	Doctor Who (2005) S01E01
            Doctor.Who.2005.8x11.Dark.Water.720p.HDTV.x264-FoV[rartv]	Doctor Who (2005) S08E11
            doctor_who_2005.8x12.death_in_heaven.720p_hdtv_x264-fov	Doctor Who (2005) S08E12
            The.Walking.Dead.S05E03.1080p.WEB-DL.DD5.1.H.264-Cyphanix[rartv]	The Walking Dead S05E03
            Community.s02e20.rus.eng.720p.Kybik.v.Kybe	Community S02E20
            Sons.of.Anarchy.S01E03	Sons of Anarchy S01E03
            The New Frontier S01E10 720p WEB H264-INFLATE[eztv] mkv	The New Frontier S01E10
            Gotham S03E17 XviD-AFG	Gotham S03E17
            Pawn.Stars.S09E13.1080p.HEVC.x265-MeGusta	Pawn Stars S09E13
            Pawn Stars -- 4x13 -- Broadsiding Lincoln.mkv	Pawn Stars S04E13
            The Vet Life S02E01 Dunk-A-Doctor 1080p ANPL WEB-DL AAC2 0 H 264-RTN	The Vet Life S02E01
            CSI Crime Scene Investigation S01 720p WEB DL DD5 1 H 264 LiebeIst[rartv]	CSI Crime Scene Investigation S01
            Futurama.S08E03.How.the.West.Was.1010001.1080p.HULU.WEB-DL.DDP5.1.H.264-FLUX.mkv	Futurama S08E03
            Futurama.COMPLETE.S01-S07.720p.BluRay.x265-HETeam	Futurama S01-S07
            Jimmy Kimmel 2017 05 03 720p HDTV DD5 1 MPEG2-CTL	Jimmy Kimmel 2017-05-03
            Series.Title.S01.Ep01.English.AC3.DL.1080p.BluRay-Sonarr	Series Title S01E01
            Series.Title.S01EP01.English.AC3.DL.1080p.BluRay-Sonarr	Series Title S01E01
            Series.Time.With.Dev1.And.Dev2.S01E20.720p.BluRay.x264-DEiMOS	Series Time With Dev1 And Dev2 S01E20
            Series S092E001 1080p ALL4 WEB-DL AAC2 0 H 264-JJunahJameson	Series S92E01
            Series Title - Temporada 2 [HDTV 720p][Cap.408]	Series Title S02
            Series.Title.1995.S03E20.HDTV.XviD-LOL	Series Title (1995) S03E20
            Series.Title.S01E07.21.0.Jump.Street.720p.WEB-DL.DD5.1.h.264-KiNGS	Series Title S01E07
            Short.Series.S26E022.HDTV.x264-FiHTV	Short Series S26E22
            Series - S3E10 - Episode #3.10 - rus 720p WEBDL (LostFilm)	Series S03E10
            Series Title - S06E13 - 5 to 9 [DVD]	Series Title S06E13
            Series Title S02E21 18 5 4 720p WEB DL DD5 1 h 264 EbP	Series Title S02E21
            Series Title [S01E05] Episode Title	Series Title S01E05
            Fireworks.Series.S01E01.2023.V2.1080p.WEB-DL.H264.AAC-SeeWEB	Fireworks Series S01E01
            [Erai-raws] Kingdom 3rd Season - 02 [1080p].mkv	Kingdom S03E02
            Grimm.INTEGRAL.MULTI.COMPLETE.BLURAY-BMTH	Grimm
            Crouching Tiger, Hidden Dragon (2000) 1080p.mkv	Crouching Tiger, Hidden Dragon (2000)
            Fast & Furious 6 (2013) 1080p.mkv	Fast & Furious 6 (2013)
            Home video 2024.mp4	Home video 2024
            Baby's first steps 1080p.mp4	Baby's first steps
            Movie Name (Director's Cut) (2010) 1080p.mkv	Movie Name (2010)
            Apocalypse.Now.1979.Redux.1080p.mkv	Apocalypse Now (1979)
            Blade.Runner.The.Final.Cut.1982.2160p.mkv	Blade Runner (1982)
            The Final Cut (2004).mkv	The Final Cut (2004)
            Uncut Gems (2019) 1080p.mkv	Uncut Gems (2019)
            A Complete Unknown (2024) 2160p.mkv	A Complete Unknown (2024)
            Doctor Strange in the Multiverse of Madness (2022) IMAX 2160p.mkv	Doctor Strange in the Multiverse of Madness (2022)
            Inception 2010 Dual Audio Hindi English 1080p.mkv	Inception (2010)
            Inception Dual Audio Hindi English 1080p.mkv	Inception
            Inception (Hindi Dubbed) 720p.mkv	Inception
            Pathaan.2023.Hindi.1080p.AMZN.WEB-DL.DDP5.1.H.264-TEPES.mkv	Pathaan (2023)
            The.Lord.of.the.Rings.The.Fellowship.of.the.Ring.2001.EXTENDED.2160p.UHD.BluRay.x265.10bit.HDR.TrueHD.7.1.Atmos-DEPTH.mkv	The Lord of the Rings The Fellowship of the Ring (2001)
            Star.Wars.Episode.IV.A.New.Hope.1977.1080p.mkv	Star Wars Episode IV A New Hope (1977)
            Star Wars Episode 4 A New Hope 1977.mkv	Star Wars Episode 4 A New Hope 1977
            Star.Wars.Episode.4.A.New.Hope.1977.1080p.mkv	Star Wars Episode 4 A New Hope (1977)
            300 (2006) 1080p.mkv	300 (2006)
            2012 (2009) 1080p.mkv	2012 (2009)
            4x4 (2019) 1080p.mkv	4x4 (2019)
            9 (2009) 1080p.mkv	9 (2009)
            Kill Bill Vol. 1 (2003) 1080p.mkv	Kill Bill Vol. 1 (2003)
            Kill.Bill.Vol.1.2003.1080p.mkv	Kill Bill Vol 1 (2003)
            S.W.A.T.2017.S01E01.720p.HDTV.x264-KILLERS.mkv	S.W.A.T. (2017) S01E01
            WALL-E (2008) 1080p.mkv	WALL-E (2008)
            Up (2009) 1080p.mkv	Up (2009)
            It (2017) 2160p.mkv	It (2017)
            Sherlock S04E03 The Final Problem 1080p.mkv	Sherlock S04E03
            Squid Game S01E01 Red Light, Green Light 1080p NF WEB-DL DDP5.1 x264.mkv	Squid Game S01E01
            The Simpsons - 01x01 - Simpsons Roasting on an Open Fire.mkv	The Simpsons S01E01
            Planet Earth III (2023) - S01E01 - Coasts (2160p BluRay x265 10bit HDR Tigole).mkv	Planet Earth III (2023) S01E01
            Foundation S02 COMPLETE 2160p ATVP WEB-DL.mkv	Foundation S02
            Game.of.Thrones.S08.2160p.UHD.BluRay.x265.mkv	Game of Thrones S08
            Better Call Saul Season 6 Episode 13.mkv	Better Call Saul S06E13
            Mad Men Season 1 Complete 1080p.mkv	Mad Men S01
            Ted Lasso 3x12 So Long, Farewell.mkv	Ted Lasso S03E12
            [SubsPlease] Sousou no Frieren - 01 (1080p) [F02B9CEE].mkv	Sousou no Frieren E01
            Frieren - 01 [1080p].mkv	Frieren E01
            Rocky - 2.mkv	Rocky - 2
            Attack on Titan S04E28 The Dawn of Humanity [1080p][HEVC][Dual Audio].mkv	Attack on Titan S04E28
            Flick.Test.Film.2024.mp4	Flick Test Film (2024)
            Spider-Man.1080p.mkv	Spider-Man
            Movie Name [DV] [HDR].mkv	Movie Name
            Movie Name (4K).mkv	Movie Name
            Movie Name HDR.mkv	Movie Name
            Movie.Name.DV.mkv	Movie Name
            Movie Name - YIFY.mkv	Movie Name
            Movie Name [YTS.AM].mp4	Movie Name
            Movie Name [1080p].mp4	Movie Name
            [Group] Movie Name.mp4	Movie Name
            movie name 2019 1080p.mkv	Movie Name (2019)
            MOVIE NAME 2019 1080P BLURAY X264.mkv	MOVIE NAME (2019)
            Movie Name - 2019 - 1080p.mkv	Movie Name (2019)
            Movie Name (2019) Hindi 720p HDRip x264 AAC 1GB ESub.mkv	Movie Name (2019)
            Movie Name 60fps.mp4	Movie Name
            Movie (2019) [HEVC 10-bit] [1080p].mkv	Movie (2019)
            Movie 1080p HEVC 10-bit.mkv	Movie
            Movie.HDR10+.2160p.mkv	Movie
            Example.Movie.2100.2160p.WEB.mkv	Example Movie 2100
            Mission Impossible - Dead Reckoning Part One (2023) [2160p] [4K] [WEB] [5.1] [YTS.MX].mkv	Mission Impossible - Dead Reckoning Part One (2023)
            Thor- Love and Thunder (2022) 1080p.mkv	Thor- Love and Thunder (2022)
            Ocean's Eleven (2001) 1080p.mkv	Ocean's Eleven (2001)
            Amélie (2001) 1080p.mkv	Amélie (2001)
            La.famille.bélier	La famille bélier
            Movie Name x264.mp4	Movie Name
            Hindi Medium (2017) 1080p.mkv	Hindi Medium (2017)
            English Vinglish (2012) 1080p.mkv	English Vinglish (2012)
            Dual (2022) 1080p.mkv	Dual (2022)
            The Sample (2014).mkv	The Sample (2014)
            Remux.mkv	Remux
            HD.mkv	HD
            The Atmos Show.mkv	The Atmos Show
            The Good German 1080p.mkv	The Good German
            Johnny English 1080p.mkv	Johnny English
            Johnny.English.1080p.BluRay.x264.mkv	Johnny English
            Movie.Name.GERMAN.1080p.BluRay.x264-GROUP.mkv	Movie Name
            Movie Name German DL 1080p.mkv	Movie Name
            Movie Name English Subtitles 720p.mkv	Movie Name
            Interstellar Hindi 720p.mkv	Interstellar
            Series.Title.S01.E.01.English.AC3.DL.1080p.BluRay-Sonarr.mkv	Series Title S01E01
            Charlotte's Web x264.mkv	Charlotte's Web
            Charlotte's.Web.WEB.x264.mkv	Charlotte's Web
            Movie.Name.WEB.x264-GROUP.mkv	Movie Name
            Interstellar.2019.60fps.mkv	Interstellar (2019)
            Interstellar.2014.23.976fps.mkv	Interstellar (2014)
            Blade.Runner.2049.5.1.x264.mkv	Blade Runner 2049
            Blade.Runner.2049.2.5GB.mkv	Blade Runner 2049
            Interstellar_10_bit_H_264.mkv	Interstellar
            INTERSTELLAR 10 BIT.mkv	INTERSTELLAR
            CHARLOTTE'S WEB 1080P 10 BIT.mkv	CHARLOTTE'S WEB
            The.U.N.C.L.E.Affair.2015.1080p.mkv	The U.N.C.L.E. Affair (2015)
            The.Man.from.U.N.C.L.E.2015.1080p.mkv	The Man from U.N.C.L.E. (2015)
            Movie.Name.Season.1.E.3.720p.mkv	Movie Name S01E03
            Interstellar.DD.5.1.mkv	Interstellar
            Interstellar.TrueHD.7.1.Atmos.mkv	Interstellar
            The.Rip.2026.1080p.NF.WEB-DL.DDP5.1.Atmos.H.264-FLUX.mkv	The Rip (2026)
            The Rip (2026) [1080p] [WEBRip] [5.1] [YTS.MX].mp4	The Rip (2026)
            Get.Real.1998.1080p.WEB-DL.mkv	Get Real (1998)
            Get Real (1998) 1080p BluRay.mkv	Get Real (1998)
            Keeping.It.Real.2001.1080p.mkv	Keeping It Real (2001)
            The.Festival.2018.1080p.WEB-DL.mkv	The Festival (2018)
            The.Real.S01E01.720p.HDTV.mkv	The Real S01E01
            Get.Real.S01E01.mkv	Get Real S01E01
            For Real 1080p.mkv	For Real
            Plan A (2021).mkv	Plan A (2021)
            Plan.A.2021.1080p.WEB-DL.mkv	Plan A (2021)
            Plan A (2019) - S01E01 - Pilot.mkv	Plan A (2019) S01E01
            Grade A (2019).mkv	Grade A (2019)
            Game of Thrones - The Complete Season 3 [HDTV].mkv	Game of Thrones S03
            Friends.The.Complete.Series.1080p.BluRay.mkv	Friends
            CHARLOTTES WEB (2006) 1080p BLURAY.mkv	CHARLOTTES WEB (2006)
            MADAME WEB (2024) 1080p HDTS.mkv	MADAME WEB (2024)
            MADAME.WEB.2024.1080p.WEB-DL.mkv	MADAME WEB (2024)
            JOHNNY.ENGLISH.1080p.BLURAY.X264.mkv	JOHNNY ENGLISH
            THE.GOOD.GERMAN.1080p.BLURAY.mkv	THE GOOD GERMAN
            THE DUTCH 1080p BLURAY.mkv	THE DUTCH
            Star Wars Episode 4 (1977).mkv	Star Wars Episode 4 (1977)
            Star.Wars.Episode.4.1977.1080p.mkv	Star Wars Episode 4 (1977)
            Star Wars - Episode 4 - A New Hope (1977) 1080p.mkv	Star Wars - Episode 4 - A New Hope (1977)
            Star Wars Ep 4 (1977).mkv	Star Wars Ep 4 (1977)
            Naruto Shippuden Ep 107 - Strange Bedfellows.mkv	Naruto Shippuden E107
            Rocky - 2 (1979).mkv	Rocky - 2 (1979)
            Golmaal - 3 (2010) Hindi 720p.mkv	Golmaal - 3 (2010)
            Housefull - 4 (2019) 1080p.mkv	Housefull - 4 (2019)
            Open.Season.2.1080p.BluRay.mkv	Open Season 2
            Open Season 2 1080p.mkv	Open Season 2
            Show Name - Season 2 [1080p].mkv	Show Name S02
            [Judas] Show (Season 2) [1080p].mkv	Show S02
            Step.Up.3D.1080p.BluRay.mkv	Step Up 3D
            Piranha.3D.1080p.BluRay.x264.mkv	Piranha 3D
            Saw.3D.1080p.BluRay.mkv	Saw 3D
            Come.Clean.1080p.WEB-DL.mkv	Come Clean
            Jackass 3D 1080p.mkv	Jackass 3D
            Avatar.2009.3D.HSBS.1080p.mkv	Avatar (2009)
            Movie.Name.3D.Half-SBS.1080p.mkv	Movie Name
            8-Bit Christmas (2021).mkv	8-Bit Christmas (2021)
            8-Bit.Christmas.2021.1080p.WEB.mkv	8-Bit Christmas (2021)
            8 Bit Christmas 2021 1080p.mkv	8 Bit Christmas (2021)
            Queen.Live - Wembley 1986.mkv	Queen Live - Wembley (1986)
            Coldplay.Live - Buenos Aires (2018).mkv	Coldplay Live - Buenos Aires (2018)
            Hello.World - The Movie (2019).mkv	Hello World - The Movie (2019)
            Monsters, Inc. (2001).mkv	Monsters, Inc. (2001)
            Jr. (2020).mkv	Jr. (2020)
            Kimi no Na wa. (2016).mkv	Kimi no Na wa (2016)
            Ready or Not... (2019).mkv	Ready or Not... (2019)
            Tick, Tick... Boom! (2021).mkv	Tick, Tick... Boom! (2021)
            #Alive (2020).mkv	#Alive (2020)
            #Selfie (2014).mkv	#Selfie (2014)
            *batteries not included (1987).mkv	*Batteries Not Included (1987)
            K.G.F Chapter 2 (2022).mkv	K.G.F Chapter 2 (2022)
            [Moozzi2] Kimi no Na wa. (Your Name.) [BD 1080p].mkv	Kimi no Na wa. (Your Name.)
            E3.2019.Press.Conference.1080p.mkv	E3 (2019)
            Episode 1.mp4	Episode 1
            S01 - E03 - Fifty-Fifty.mkv	S01E03
            (Movie Name) 2019 1080p.mkv	Movie Name (2019)
            Movie Name Full HD.mkv	Movie Name
            Movie Name (Full HD 1080p).mkv	Movie Name
            Movie Name Ultra HD.mkv	Movie Name
            Movie Name 4K Ultra HD.mkv	Movie Name
            Movie Name Dolby Atmos 1080p.mkv	Movie Name
            Movie Name Dolby Digital 5.1.mkv	Movie Name
            Movie Name BR Rip.mkv	Movie Name
            Animal Full Movie HD 1080p.mkv	Animal
            Movie Name 60 fps.mp4	Movie Name
            Movie Name 4K 60 FPS.mp4	Movie Name
            Movie Name 700 MB.mkv	Movie Name
            Movie Name 640 Kbps.mkv	Movie Name
            Movie Name 1080 60fps.mkv	Movie Name
            Movie Name 4K60.mp4	Movie Name
            Movie Name 4k60fps.mp4	Movie Name
            Movie Name HFR.mkv	Movie Name
            Movie Name SBS.mkv	Movie Name
            Movie Name Open Matte.mkv	Movie Name
            Movie Name IMAX Enhanced.mkv	Movie Name
            Movie Name DV P8.mkv	Movie Name
            Movie Name Dolby Vision Profile 8.1.mkv	Movie Name
            Movie Name NF.mkv	Movie Name
            Movie Name Netflix.mkv	Movie Name
            Movie Name Disney+.mkv	Movie Name
            Movie Name HBO Max.mkv	Movie Name
            Movie Name Hotstar.mkv	Movie Name
            Movie Name (Hindi).mkv	Movie Name
            Movie Name (English) 1080p.mkv	Movie Name
            Movie Name [English] [1080p].mkv	Movie Name
            @ExampleChannel - Jawan (2023) 1080p.mkv	Jawan (2023)
            Join @xyz Jawan 2023 1080p.mkv	Jawan (2023)
            TG@Example_Hub - Jawan (2023).mkv	Jawan (2023)
            1XBET Jawan 2023.mkv	Jawan 2023
            1XBET - Movie Name (2019).mkv	Movie Name (2019)
            Movierulz - Leo (2023) 1080p.mkv	Leo (2023)
            OxTorrent.com Movie Name 2019 1080p.mkv	Movie Name (2019)
            Torrent9.ws Movie Name 2019.mkv	Movie Name 2019
            www_TamilBlasters_lol_Leo_2023_1080p.mkv	Leo (2023)
            TamilBlasters_Leo_2023_1080p.mkv	Leo (2023)
            Downloaded from site.com - Movie Name (2019).mkv	Movie Name (2019)
            YTS.MX Movie Name (2019).mp4	Movie Name (2019)
            4K HDR Movie Name (2019).mkv	Movie Name (2019)
            HDR - Movie Name.mkv	Movie Name
            2019 - Movie Name 1080p.mkv	Movie Name (2019)
            Inception+2010+1080p+BluRay.mkv	Inception (2010)
            Inception%202010%201080p.mkv	Inception (2010)
            Frieren - 28 END [1080p].mkv	Frieren E28
            Nisekoi - 20 Final.mkv	Nisekoi E20
            [Group] Show Name - 01 - Episode Title [1080p].mkv	Show Name E01
            Galaxy S23 4K.mp4	Galaxy S23
            Samsung Galaxy S25 Ultra 8K Demo.mp4	Samsung Galaxy S25 Ultra 8K Demo
            e.t.the.extra-terrestrial.1982.1080p.mkv	E.T. the Extra-Terrestrial (1982)
            s.w.a.t.2017.s01e01.720p.mkv	S.W.A.T. (2017) S01E01
            Movie Name.2019.1080p.mkv	Movie Name (2019)
            1. Детские игры. 1988. 1080p. HEVC. 10bit..mkv	1. Детские игры (1988)
            Prehistoric park.3iz6.Supercroc.DVDRip.Xvid.avi	Prehistoric park 3iz6 Supercroc
            Safe .Title.2024.1080p.WEB.mp4	Safe Title (2024)
            The Sample (2014) 1080p.mkv	The Sample (2014)
            Movie.Name.PROPER.2019.1080p.mkv	Movie Name (2019)
            Movie.Name.2019.PROPER.1080p.mkv	Movie Name (2019)
            Movie Name REMASTERED 1080p.mkv	Movie Name
            Movie Name Remastered 4K.mkv	Movie Name
            [REC] (2007) 1080p.mkv	[REC] (2007)
            [REC] S01E01.mkv	[REC] S01E01
            2001 - A Space Odyssey (1968).mkv	2001 - A Space Odyssey (1968)
            1984 - Nineteen Eighty-Four (1984).mkv	1984 - Nineteen Eighty-Four (1984)
            1883 - Season 1 Episode 1.mkv	1883 S01E01
            MADAME WEB (2024) Hindi 1080p.mkv	MADAME WEB (2024)
            MADAME WEB 2024 Hindi Dubbed 720p HDRip.mkv	MADAME WEB (2024)
            CHARLOTTES WEB (2006) Dual Audio 1080p.mkv	CHARLOTTES WEB (2006)
            DARK WEB (2019) Org Auds 720p.mkv	DARK WEB (2019)
            Dark.WEB.2019.1080p.WEB-DL.mkv	Dark WEB (2019)
            [TGx] 2001 A Space Odyssey 1968 1080p.mkv	2001 A Space Odyssey (1968)
            [Group] 1917 (2019).mkv	1917 (2019)
            [Group] 2012 (2009).mkv	2012 (2009)
            [TGx] 1917.2019.1080p.mkv	1917 (2019)
            [SubsPlease] 1917 - 01 (1080p) [ABCD1234].mkv	1917 E01
            [SubsPlease] 300 - 01 (1080p).mkv	300 E01
            [Group] Show Name - 01 (2019) [1080p].mkv	Show Name E01
            [REC] - S01E01 - Pilot.mkv	[REC] S01E01
            (Movie Name) 2019 1080p.mkv	Movie Name (2019)
            Room 1080 (2019).mkv	Room 1080 (2019)
            Flight 720 1080p.mkv	Flight 720
            One.Piece.1080.1080p.WEB.mkv	One Piece 1080
            Movie.Name.1080.60.fps.mkv	Movie Name
            F1.TV Grand Prix 2023.mp4	F1 TV Grand Prix (2023)
            24.Live Another Day S01E01.mkv	24 Live Another Day S01E01
            The Lego Movie 2.The Second Part 2019 1080p.mkv	The Lego Movie 2 The Second Part (2019)
            Star Wars.Episode IV.A New Hope.1977.mkv	Star Wars Episode IV A New Hope (1977)
            Kill Bill Vol.1 2003 1080p.mkv	Kill Bill Vol 1 (2003)
            Kill Bill Vol. 1 (2003) 1080p.mkv	Kill Bill Vol. 1 (2003)
            Plan B.The Movie (2019).mkv	Plan B The Movie (2019)
            Ocean's Eleven. 2001. 1080p.mkv	Ocean's Eleven (2001)
            Movie Name. 1080p.mkv	Movie Name
            Movie Name . 2019 . 1080p.mkv	Movie Name (2019)
            Monsters, Inc. (2001).mkv	Monsters, Inc. (2001)
            Ready or Not... (2019).mkv	Ready or Not... (2019)
            S.H.I.E.L.D. (2013).mkv	S.H.I.E.L.D. (2013)
            The Killing (Danish) S01E01.mkv	The Killing (Danish) S01E01
            Movie Name (Hindi) (2019).mkv	Movie Name (2019)
            Euro 2016 GB Highlights.mp4	Euro 2016 GB Highlights
            Profile 5 (2019).mkv	Profile 5 (2019)
            Full Movie (2019).mkv	Full Movie (2019)
            Open Matte (2019).mkv	Open Matte (2019)
            Ultra HD Planet (2019).mkv	Ultra HD Planet (2019)
            From @home Video.mp4	From @home Video
            Animal Full Movie HD 1080p.mkv	Animal
            Movie Name Dolby Vision Profile 8.1.mkv	Movie Name
            Jawan #2023 #Hindi #720p.mkv	Jawan (2023)
            #Alive (2020).mkv	#Alive (2020)
        """.trimIndent().lines().filter(String::isNotBlank).map { line ->
            val (name, expected) = line.split('\t').also { check(it.size == 2) { "bad row: $line" } }
            name to expected
        }
    }
}
