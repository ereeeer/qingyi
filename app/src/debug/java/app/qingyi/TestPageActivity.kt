package app.qingyi
import android.app.Activity
import android.os.Bundle
import android.widget.*
class TestPageActivity : Activity() {
  override fun onCreate(b: Bundle?) {
    super.onCreate(b)
    getSharedPreferences("s", MODE_PRIVATE).edit().putInt("autoRecord", 22).apply()
    val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(56, 120, 56, 80) }
    val paras = listOf(
      "The quick brown fox jumps over the lazy dog near the river bank.",
      "Learning a new language takes patience, practice, and a little courage every day.",
      "The city library opens early in the morning and closes late at night.",
      "She packed her bag, checked the weather, and walked to the station before sunrise.",
      "Good software should be fast, stable, and easy for ordinary people to use.",
      "The mountain road winds through pine forests and small villages beside the lake.",
      "Please remember to save your work before you close the application window.",
      "Scientists discovered a new species of frog in the rainforest last year.",
      "The train to the capital leaves every hour from platform number three.",
      "Fresh bread, hot soup, and a cup of tea make a simple winter dinner.",
      "He studied mathematics at university and now teaches children in his hometown.",
      "The museum will display ancient maps, paintings, and photographs this spring.",
      "Walking along the beach at sunset, we watched the waves roll onto the sand.",
      "A healthy diet includes vegetables, fruit, whole grains, and enough clean water.",
      "The committee agreed to repair the bridge before the rainy season begins.",
      "Her voice was calm and clear as she explained the plan to the whole team.",
      "Travelers should keep their passports safe and arrive at the airport early.",
      "The old lighthouse has guided ships safely into the harbor for a hundred years.",
      "Reading books before bed helps many people relax and sleep more deeply.",
      "The garden is full of roses, sunflowers, and herbs that smell wonderful in summer.",
      "Engineers tested the new bridge design with computer models and real measurements.",
      "If you practice speaking English every day, your confidence will grow quickly.",
      "The market sells fresh fish, local cheese, honey, and vegetables from nearby farms.",
      "Children laughed and played in the park while their parents talked under the trees.",
      "This translation test checks whether words stay in place while the page scrolls."
    )
    paras.forEachIndexed { i, p ->
      box.addView(TextView(this).apply { text = "Story ${i+1}: $p"; textSize = 21f; setPadding(0, 36, 0, 36); setLineSpacing(0f, 1.25f) })
    }
    setContentView(ScrollView(this).apply { addView(box) })
  }
}
