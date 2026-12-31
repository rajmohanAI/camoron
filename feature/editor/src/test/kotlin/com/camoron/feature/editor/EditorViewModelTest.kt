package com.camoron.feature.editor

import android.graphics.Bitmap
import com.camoron.domain.model.Adjustment
import com.camoron.domain.model.CapturedImage
import com.camoron.domain.model.EditLook
import com.camoron.domain.model.FaceScene
import com.camoron.domain.model.GlassesStyle
import com.camoron.domain.model.TryOn
import com.camoron.domain.model.PhotoEdit
import com.camoron.domain.repository.PhotoEditor
import com.camoron.domain.repository.PhotoLibrary
import com.camoron.domain.model.Entitlement
import com.camoron.domain.model.TrialStatus
import com.camoron.domain.repository.TrialRepository
import com.camoron.domain.usecase.ObserveTrial
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class EditorViewModelTest {

    private val library = object : PhotoLibrary {
        override suspend fun recentPhotos(limit: Int): List<String> = emptyList()
        override suspend fun read(uri: String): CapturedImage = error("Not in this test")
        override suspend fun saveEdited(image: CapturedImage): String = "content://edited"
    }
    private val editor = object : PhotoEditor {
        override suspend fun render(photo: CapturedImage, edit: PhotoEdit, scene: FaceScene): CapturedImage = photo
    }
    private val scanner = object : SceneScanner {
        override fun scan(bitmap: Bitmap): FaceScene = FaceScene.EMPTY
        override fun close() = Unit
    }
    private val picker = object : ObjectPicker {
        override fun pick(bitmap: Bitmap, x: Float, y: Float): PickedObject? = null
        override fun close() = Unit
    }
    /** The free trial, driven by hand: in the trial unless a test ends it. */
    private val trialStatus = MutableStateFlow(TrialStatus.at(TRIAL_START, TRIAL_START))
    private val trial = object : ObserveTrial(
        object : TrialRepository {
            override val trialStartedAtMillis = flowOf(TRIAL_START)
        },
        now = { TRIAL_START },
    ) {
        override fun invoke() = trialStatus
    }

    // Made after setUp, since the view model starts following the trial straight away.
    private val viewModel by lazy { EditorViewModel(library, editor, scanner, picker, trial) }

    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `during the trial every editor tab opens`() {
        EditorTab.entries.forEach { tab ->
            viewModel.selectTab(tab)
            assertThat(viewModel.state.value.tab).isEqualTo(tab)
        }
        assertThat(viewModel.state.value.plusPrompt).isFalse()
    }

    @Test
    fun `after the trial a plus tab explains plus instead of opening`() {
        viewModel.selectTab(EditorTab.ADJUST)
        trialStatus.value = TrialStatus.at(TRIAL_START, TRIAL_START + TrialStatus.TRIAL_DAYS * TrialStatus.DAY_MILLIS)
        val state = viewModel.state.value
        assertThat(state.entitlement).isEqualTo(Entitlement.Free)
        // With today's Free list no editor tab is free, so the editor only explains Plus.
        assertThat(state.allLocked).isEqualTo(EditorTab.entries.all { state.isLocked(it) })
        if (state.allLocked) assertThat(state.plusPrompt).isTrue()
        viewModel.dismissPlusPrompt()
        viewModel.selectTab(EditorTab.TRY_ON)
        assertThat(viewModel.state.value.plusPrompt).isTrue()
    }

    @Test
    fun `a slider drag is one undo step`() {
        viewModel.setAdjustment(Adjustment.EXPOSURE, 0.1f)
        viewModel.setAdjustment(Adjustment.EXPOSURE, 0.2f)
        viewModel.setAdjustment(Adjustment.EXPOSURE, 0.3f)
        viewModel.commit()
        assertThat(viewModel.state.value.canUndo).isTrue()
        viewModel.undo()
        assertThat(viewModel.state.value.edit.value(Adjustment.EXPOSURE)).isEqualTo(0f)
        assertThat(viewModel.state.value.canUndo).isFalse()
        viewModel.redo()
        assertThat(viewModel.state.value.edit.value(Adjustment.EXPOSURE)).isEqualTo(0.3f)
    }

    @Test
    fun `a new change after undo drops the redo steps`() {
        viewModel.selectLook(EditLook.FILM)
        viewModel.selectLook(EditLook.NOIR)
        viewModel.undo()
        assertThat(viewModel.state.value.edit.look).isEqualTo(EditLook.FILM)
        viewModel.setAdjustment(Adjustment.GRAIN, 0.5f)
        viewModel.commit()
        assertThat(viewModel.state.value.canRedo).isFalse()
        assertThat(viewModel.state.value.hasChanges).isTrue()
    }

    @Test
    fun `trying something on is one undo step`() {
        viewModel.setTryOn(TryOn(glasses = GlassesStyle.AVIATOR))
        assertThat(viewModel.state.value.hasChanges).isTrue()
        viewModel.undo()
        assertThat(viewModel.state.value.edit.tryOn.isNone).isTrue()
    }

    @Test
    fun `resetting an adjustment removes it`() {
        viewModel.setAdjustment(Adjustment.CONTRAST, 0.4f)
        viewModel.commit()
        viewModel.resetAdjustment(Adjustment.CONTRAST)
        assertThat(viewModel.state.value.edit.adjustments).isEmpty()
        assertThat(viewModel.state.value.hasChanges).isFalse()
    }

    @Test
    fun `erasing with nothing selected changes nothing`() {
        viewModel.eraseSelection()
        assertThat(viewModel.state.value.hasChanges).isFalse()
        assertThat(viewModel.state.value.canUndo).isFalse()
        viewModel.selectEraseTool(EraseTool.BRUSH)
        viewModel.setBrushSize(2f)
        assertThat(viewModel.state.value.eraseTool).isEqualTo(EraseTool.BRUSH)
        assertThat(viewModel.state.value.brushSize).isEqualTo(1f)
    }
}

private const val TRIAL_START = 1_000_000_000_000L
