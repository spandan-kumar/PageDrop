/*
 * Copyright (C) 2022 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package app.pagedrop

import android.app.Application
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import app.pagedrop.metadata.BookMetadataLookup
import app.pagedrop.metadata.MetadataSettings
import app.pagedrop.transfer.service.AppForeground
import app.pagedrop.transfer.service.NotificationHelper
import app.pagedrop.update.UpdateManager
import app.pagedrop.update.UpdateScheduler
import app.pagedrop.transfer.ssh.KindleSsh
import dagger.hilt.android.HiltAndroidApp
import app.pagedrop.data.BookRepository
import app.pagedrop.data.KindleSettings
import app.pagedrop.data.SendFormatSettings
import app.pagedrop.data.di.ApplicationScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltAndroidApp
class PageDrop : Application() {
    @Inject lateinit var metadataSettings: MetadataSettings
    @Inject lateinit var updateScheduler: UpdateScheduler
    @Inject lateinit var updateManager: UpdateManager
    @Inject lateinit var sendFormatSettings: SendFormatSettings
    @Inject lateinit var kindleSettings: KindleSettings
    @Inject lateinit var bookRepository: BookRepository
    @Inject @ApplicationScope lateinit var appScope: CoroutineScope

    override fun onCreate() {
        super.onCreate()
        BookMetadataLookup.init(metadataSettings)
        PDFBoxResourceLoader.init(applicationContext)
        NotificationHelper.createChannel(this)
        AppForeground.register(this)
        KindleSsh.init(this)
        updateManager.onAppStart()
        updateScheduler.sync()
        // Decided once, off the main thread: what Send format a user who never chose one gets.
        appScope.launch(Dispatchers.IO) {
            sendFormatSettings.decideDefault {
                kindleSettings.host.isNotBlank() || bookRepository.getBooks().first().isNotEmpty()
            }
        }
    }
}
